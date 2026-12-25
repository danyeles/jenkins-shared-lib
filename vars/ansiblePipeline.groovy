// Runs the Ansible playbooks that configure the hosts themselves (packages, services).
// Playbooks and inventory live in a private repo, not in this public library.
//
// Jenkins credentials (type "SSH Username with private key"):
//   homelab-deploy-key  read-only GitHub deploy key for the private repo
//   ansible-ssh         key of the "ansible" user on the managed hosts
// and (type "Secret text"):
//   ntfy-token          ntfy access token for host alerts
def call(Map args = [:]) {
    def repoUrl = args.repo ?: 'git@github.com:danyeles/homelab.git'
    def ansibleDir = args.dir ?: 'ansible'

    pipeline {
        agent any

        options {
            disableConcurrentBuilds()
        }

        parameters {
            choice(
                name: 'MODO',
                choices: ['Revisar', 'Aplicar'],
                description: 'Revisar = --check --diff, no cambia nada. Aplicar = hace los cambios.'
            )
            string(name: 'PLAYBOOK', defaultValue: 'site.yml', description: 'Playbook dentro de playbooks/')
            string(name: 'TAGS', defaultValue: '', description: 'Solo estas partes, separadas por comas (p. ej. vnstat). Vacío = todo.')
            string(name: 'LIMIT', defaultValue: '', description: 'Solo estas máquinas (p. ej. thegrid). Vacío = todas.')
        }

        environment {
            REPO_URL = "${repoUrl}"
            ANSIBLE_DIR = "${ansibleDir}"
            ANSIBLE_FORCE_COLOR = '0'
        }

        stages {
            stage('Validate') {
                steps {
                    script {
                        // Parameters reach the shell; allow only plain names.
                        if (!(params.PLAYBOOK ==~ /[A-Za-z0-9._-]+\.ya?ml/)) {
                            error "PLAYBOOK must be a file name like site.yml"
                        }
                        if (!(params.TAGS ==~ /[A-Za-z0-9_,-]*/)) {
                            error "TAGS: only letters, numbers, '-', '_' and commas"
                        }
                        if (!(params.LIMIT ==~ /[A-Za-z0-9_,.:!*-]*/)) {
                            error "LIMIT: only host or group names"
                        }
                    }
                }
            }

            stage('Checkout') {
                steps {
                    deleteDir()
                    withCredentials([sshUserPrivateKey(credentialsId: 'homelab-deploy-key', keyFileVariable: 'GIT_KEY')]) {
                        sh '''
                            mkdir -p "$JENKINS_HOME/.ssh"
                            export GIT_SSH_COMMAND="ssh -i $GIT_KEY -o IdentitiesOnly=yes -o StrictHostKeyChecking=accept-new -o UserKnownHostsFile=$JENKINS_HOME/.ssh/known_hosts_github"
                            git clone --depth 1 "$REPO_URL" repo
                        '''
                    }
                }
            }

            stage('Galaxy') {
                steps {
                    sh '''
                        cd "repo/$ANSIBLE_DIR"
                        if [ -f requirements.yml ] && [ "$(yq '((.roles // []) + (.collections // [])) | length' requirements.yml)" -gt 0 ]; then
                            ansible-galaxy install -r requirements.yml
                        else
                            echo "requirements.yml is empty; nothing to install"
                        fi
                    '''
                }
            }

            stage('Ansible') {
                steps {
                    withCredentials([
                        sshUserPrivateKey(credentialsId: 'ansible-ssh', keyFileVariable: 'ANSIBLE_KEY'),
                        // Read by playbooks through lookup('env', 'NTFY_TOKEN').
                        string(credentialsId: 'ntfy-token', variable: 'NTFY_TOKEN')
                    ]) {
                        sh '''
                            cd "repo/$ANSIBLE_DIR"
                            export ANSIBLE_PRIVATE_KEY_FILE="$ANSIBLE_KEY"
                            # Trust each host on first connection and remember it in jenkins_home.
                            export ANSIBLE_SSH_ARGS="-o StrictHostKeyChecking=accept-new -o UserKnownHostsFile=$JENKINS_HOME/.ssh/known_hosts_ansible -o ControlMaster=auto -o ControlPersist=60s"

                            set -- "playbooks/$PLAYBOOK"
                            if [ "$MODO" != "Aplicar" ]; then set -- "$@" --check --diff; fi
                            if [ -n "$TAGS" ]; then set -- "$@" --tags "$TAGS"; fi
                            if [ -n "$LIMIT" ]; then set -- "$@" --limit "$LIMIT"; fi

                            ansible-playbook "$@"
                        '''
                    }
                }
            }
        }
    }
}
