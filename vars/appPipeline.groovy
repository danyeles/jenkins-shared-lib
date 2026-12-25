def call(Map args = [:]) {
    def cfg = [:]
    def fullImage = ''

    pipeline {
        agent any

        parameters {
            choice(
                name: 'ACTION',
                choices: ['Deploy', 'Update', 'Stop and Run', 'Delete'],
                description: 'Select the deployment action'
            )
        }

        stages {

            stage('Load Config') {
                steps {
                    script {
                        if (!args.configFile) {
                            error "configFile parameter is required"
                        }

                        // Load YAML from shared library resources
                        cfg = readYaml text: libraryResource(args.configFile)

                        // Utility job? Run a different pipeline.
                        if (cfg.utility) {
                            echo "Running utility pipeline for ${args.appName}"
                            runUtilityPipeline(cfg)
                            currentBuild.result = 'SUCCESS'
                            return
                        }

                        def image = cfg.image?.toString()?.trim()
                        if (!image) {
                            error "Image is required in ${args.configFile}"
                        }

                        // Preserve an image tag or digest already included in the image reference.
                        def imageName = image.substring(image.lastIndexOf('/') + 1)
                        fullImage = image.contains('@') || imageName.contains(':')
                            ? image
                            : "${image}:${cfg.tag ?: 'latest'}"

                        echo "Loaded config for ${args.appName}"
                        echo "Using image: ${fullImage}"
                    }
                }
            }

            stage('Pull Image (Update only)') {
                when { expression { params.ACTION == 'Update' && !cfg.utility } }
                steps {
                    sh "docker pull ${fullImage}"
                }
            }

            stage('Check Existing Container') {
                when { expression { !cfg.utility } }
                steps {
                    script {
                        env.EXISTING_CONTAINER_ID = sh(
                            script: "docker ps -aq --filter 'name=^/${cfg.container}\$'",
                            returnStdout: true
                        ).trim()

                        echo env.EXISTING_CONTAINER_ID ? "Container exists" : "Container does not exist"
                    }
                }
            }

            stage('Perform Action') {
                when { expression { !cfg.utility } }
                steps {
                    script {
                        def existingContainerId = env.EXISTING_CONTAINER_ID

                        //
                        // DELETE ACTION
                        //
                        if (params.ACTION == 'Delete') {
                            if (existingContainerId) {
                                echo "Deleting container ${cfg.container}"
                                sh """
                                    docker stop ${cfg.container} || true
                                    docker rm ${cfg.container} || true
                                """
                            } else {
                                echo "Container ${cfg.container} does not exist; nothing to delete"
                            }
                            return
                        }

                        //
                        // Required mounts: fail instead of letting Docker create
                        // the path on the OS disk when a data disk is not mounted
                        //
                        cfg.require_mounts?.each { m ->
                            def mountPath = m.toString().trim()
                            if (sh(script: "mountpoint -q '${mountPath}'", returnStatus: true) != 0) {
                                error "${mountPath} is not a mounted filesystem; mount the disk (and restart Jenkins if it was mounted after Jenkins started) before deploying ${cfg.container}"
                            }
                        }

                        //
                        // Config files shipped as shared library resources
                        // (the repo is the source of truth: Deploy/Update overwrite them)
                        //
                        if (params.ACTION == 'Deploy' || params.ACTION == 'Update') {
                            cfg.config_files?.each { f ->
                                if (!f.resource || !f.dest) {
                                    error "config_files entries require 'resource' and 'dest'"
                                }
                                def tmpName = ".cfg-${cfg.container}-" + f.resource.toString().replaceAll('[^A-Za-z0-9._-]', '_')
                                writeFile file: tmpName, text: libraryResource(f.resource.toString())
                                sh "install -D -m 644 '${tmpName}' '${f.dest}'"
                                echo "Wrote ${f.resource} to ${f.dest}"
                            }
                        }

                        //
                        // Build docker run command dynamically
                        //

                        def runCmd = []
                        runCmd << "docker run -d"
                        runCmd << "--name ${cfg.container}"
                        runCmd << "--restart ${cfg.restart ?: 'always'}"

                        // Supplementary groups
                        if (params.ACTION != 'Stop and Run') {
                            cfg.group_add?.each { group ->
                                def groupId = group.toString().trim()
                                if (groupId == '${RENDER_GID}') {
                                    groupId = env.RENDER_GID?.trim()
                                    if (!groupId || !(groupId ==~ /\d+/)) {
                                        error "RENDER_GID must be set to the host render group ID before deploying ${cfg.container}"
                                    }
                                } else if (!(groupId ==~ /\d+/)) {
                                    error "group_add entries must be numeric group IDs or '\${RENDER_GID}'"
                                }
                                runCmd << "--group-add ${groupId}"
                            }
                        }

                        // Ports
                        cfg.ports?.each { p ->
                            runCmd << "-p ${p}"
                        }

                        // Environment variables
                        cfg.env?.each { k, v ->
                            runCmd << "-e ${k}=${v}"
                        }

                        // Environment variables built from Jenkins "Secret text" credentials.
                        // Only the name goes on the command line (-e NAME); Docker reads the
                        // value from the environment, so the secret never appears in the log.
                        def secretBindings = []
                        def secretEnv = []
                        cfg.secret_env?.each { k, v ->
                            def name = k.toString().trim()
                            def credId = v?.credential?.toString()?.trim()
                            def template = v?.template?.toString()
                            if (!(name ==~ /[A-Z_][A-Z0-9_]*/)) {
                                error "secret_env names must look like SOME_VAR"
                            }
                            if (!credId || !(credId ==~ /[A-Za-z0-9._-]+/)) {
                                error "secret_env.${name} needs a 'credential' ID"
                            }
                            if (!template || template.count('{secret}') != 1) {
                                error "secret_env.${name}.template must contain {secret} exactly once"
                            }
                            def credVar = "SECRET_ENV_${secretBindings.size()}"
                            secretBindings << string(credentialsId: credId, variable: credVar)
                            secretEnv << [name: name, credVar: credVar, template: template]
                            runCmd << "-e ${name}"
                        }

                        // Volumes
                        cfg.volumes?.each { v ->
                            runCmd << "-v ${v}"
                        }

                        // Devices
                        cfg.devices?.each { device ->
                            runCmd << "--device ${device}"
                        }

                        // Linux capabilities (for example SYS_RAWIO for SMART)
                        cfg.cap_add?.each { cap ->
                            def capName = cap.toString().trim()
                            if (!(capName ==~ /[A-Z_]+/)) {
                                error "cap_add entries must be capability names like SYS_RAWIO"
                            }
                            runCmd << "--cap-add ${capName}"
                        }

                        // Pass every physical disk of the host (sdX, nvmeN) for SMART tools.
                        // Read from the host's /sys/block through a throwaway container, so a
                        // disk added later is picked up on the next Deploy/Update.
                        if (cfg.smart_disks) {
                            def blocks = sh(
                                script: "docker run --rm alpine ls /sys/block",
                                returnStdout: true
                            ).trim().split(/\s+/)
                            def disks = []
                            blocks.each { b ->
                                if (b ==~ /sd[a-z]+/) {
                                    disks << "/dev/${b}"
                                } else if (b ==~ /nvme\d+n\d+/) {
                                    def ctrl = "/dev/" + b.replaceAll(/n\d+$/, '')
                                    if (!disks.contains(ctrl)) {
                                        disks << ctrl
                                    }
                                }
                            }
                            if (!disks) {
                                error "smart_disks: no sdX or nvme disks found on the host"
                            }
                            echo "SMART disks: ${disks.join(', ')}"
                            disks.each { d -> runCmd << "--device ${d}" }
                        }

                        // Extra docker flags
                        if (cfg.docker_extra?.read_only) {
                            runCmd << "--read-only"
                        }

                        if (cfg.docker_extra?.stop_timeout) {
                            runCmd << "--stop-timeout ${cfg.docker_extra.stop_timeout}"
                        }

                        if (cfg.docker_extra?.shm_size) {
                            def shmSize = cfg.docker_extra.shm_size.toString().trim()
                            if (!(shmSize ==~ /(?i)\d+[bkmg]?b?/)) {
                                error "docker_extra.shm_size must look like 512m or 1g"
                            }
                            runCmd << "--shm-size ${shmSize}"
                        }

                        cfg.docker_extra?.tmpfs?.each { t ->
                            runCmd << "--tmpfs ${t}"
                        }

                        // Append image
                        runCmd << fullImage

                        // Arguments for the image's entrypoint (for example ntfy's "serve")
                        cfg.command?.each { a ->
                            def arg = a.toString().trim()
                            if (!(arg ==~ /[A-Za-z0-9._\/=:-]+/)) {
                                error "command arguments may only contain letters, digits and . _ / = : -"
                            }
                            runCmd << arg
                        }

                        def finalRunCmd = runCmd.join(" \\\n    ")

                        //
                        // ACTION HANDLING
                        //

                        def runAction = {
                            if (params.ACTION == 'Update' && existingContainerId) {

                                echo "Updating container ${cfg.container}"

                                sh """
                                    docker rm -f ${cfg.container}
                                    ${finalRunCmd}
                                """

                            } else if (params.ACTION == 'Deploy' && existingContainerId) {

                                echo "Replacing existing container ${cfg.container} using the configured image"

                                sh """
                                    docker rm -f ${cfg.container}
                                    ${finalRunCmd}
                                """

                            } else if (params.ACTION == 'Stop and Run' && existingContainerId) {

                                echo "Restarting container ${cfg.container} without updating image"

                                sh """
                                    docker stop ${cfg.container}
                                    docker start ${cfg.container}
                                """

                            } else {

                                echo "Deploying new container ${cfg.container}"

                                sh """
                                    ${finalRunCmd}
                                """
                            }
                        }

                        if (secretBindings) {
                            withCredentials(secretBindings) {
                                def envList = []
                                for (e in secretEnv) {
                                    envList << ("${e.name}=" + e.template.replace('{secret}', env."${e.credVar}".toString()))
                                }
                                withEnv(envList) { runAction() }
                            }
                        } else {
                            runAction()
                        }
                    }
                }
            }
        }
    }
}


//
// UTILITY PIPELINE
//
def runUtilityPipeline(cfg) {

    pipeline {
        agent any

        stages {

            stage('Run Utility Task') {
                steps {
                    script {

                        if (cfg.container == null) {
                            error "Utility job requires 'container' in YAML"
                        }

                        echo "Running utility task for container: ${cfg.container}"

                        sh """
                        if ! docker ps -a --format '{{.Names}}' | grep -q '^${cfg.container}\$'; then
                            echo "ERROR: Container '${cfg.container}' not found."
                            exit 1
                        fi

                        echo "Extracting temporary admin password (if available)..."
                        docker logs ${cfg.container} 2>&1 | grep -i 'temporary password' \
                            || echo "No temporary password found. The container may have already been initialized."
                        """
                    }
                }
            }
        }
    }
}
