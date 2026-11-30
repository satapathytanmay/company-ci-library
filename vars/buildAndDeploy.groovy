def call(Map config = [:]) {

    pipeline {

        agent any

        options {
            disableConcurrentBuilds()
            timestamps()
        }

        environment {
            AWS_REGION = 'ap-southeast-2'
        }

        stages {

            stage('Validate Configuration') {
                steps {
                    script {
                        def requiredFields = [
                            'appName',
                            'ecrRepository',
                            'gitOpsRepo',
                            'gitOpsBranch',
                            'gitOpsCredentialsId',
                            'valuesFile'
                        ]

                        requiredFields.each { field ->
                            if (!config[field]) {
                                error "Missing required configuration: ${field}"
                            }
                        }

                        env.APP_NAME = config.appName
                        env.ECR_REPOSITORY = config.ecrRepository

                        env.GITOPS_REPO = config.gitOpsRepo
                        env.GITOPS_BRANCH = config.gitOpsBranch
                        env.GITOPS_CREDENTIALS = config.gitOpsCredentialsId
                        env.VALUES_FILE = config.valuesFile

                        echo "Application: ${env.APP_NAME}"
                        echo "ECR Repository: ${env.ECR_REPOSITORY}"
                        echo "GitOps Repository: ${env.GITOPS_REPO}"
                        echo "GitOps Branch: ${env.GITOPS_BRANCH}"
                        echo "Values File: ${env.VALUES_FILE}"
                    }
                }
            }

            stage('Checkout') {
                steps {
                    checkout scm
                }
            }

            stage('Build and Test') {
                steps {
                    sh '''
                        set -eu

                        chmod +x mvnw
                        ./mvnw clean verify
                    '''
                }
            }

            stage('Generate Image Tag') {
                steps {
                    script {
                        env.GIT_COMMIT_SHA = sh(
                            script: 'git rev-parse --short=12 HEAD',
                            returnStdout: true
                        ).trim()

                        env.IMAGE_TAG = "${env.GIT_COMMIT_SHA}-${env.BUILD_NUMBER}"

                        echo "Git Commit: ${env.GIT_COMMIT_SHA}"
                        echo "Docker Image Tag: ${env.IMAGE_TAG}"
                    }
                }
            }

            stage('Build Docker Image') {
                steps {
                    sh '''
                        set -eu

                        docker build \
                            -t ${ECR_REPOSITORY}:${IMAGE_TAG} .
                    '''
                }
            }

            stage('Authenticate with AWS ECR') {
                steps {
                    script {
                        env.AWS_ACCOUNT_ID = sh(
                            script: '''
                                aws sts get-caller-identity \
                                    --query Account \
                                    --output text
                            ''',
                            returnStdout: true
                        ).trim()

                        env.ECR_REGISTRY =
                            "${env.AWS_ACCOUNT_ID}.dkr.ecr.${env.AWS_REGION}.amazonaws.com"
                    }

                    sh '''
                        set -eu

                        aws ecr get-login-password \
                            --region ${AWS_REGION} |
                        docker login \
                            --username AWS \
                            --password-stdin ${ECR_REGISTRY}
                    '''
                }
            }

            stage('Push Image to ECR') {
                steps {
                    sh '''
                        set -eu

                        docker tag \
                            ${ECR_REPOSITORY}:${IMAGE_TAG} \
                            ${ECR_REGISTRY}/${ECR_REPOSITORY}:${IMAGE_TAG}

                        docker push \
                            ${ECR_REGISTRY}/${ECR_REPOSITORY}:${IMAGE_TAG}
                    '''
                }
            }

            stage('Update GitOps Repository') {
                steps {
                    dir('retail-gitops') {

                        checkout([
                            $class: 'GitSCM',
                            branches: [[name: "*/${env.GITOPS_BRANCH}"]],
                            userRemoteConfigs: [[
                                url: env.GITOPS_REPO,
                                credentialsId: env.GITOPS_CREDENTIALS
                            ]]
                        ])

                        sh '''
                            set -eu

                            if ! command -v yq >/dev/null 2>&1; then
                                echo "ERROR: yq version 4 is required"
                                exit 1
                            fi

                            test -f "${VALUES_FILE}"

                            export IMAGE_TAG="${IMAGE_TAG}"

                            yq -i '.image.tag = strenv(IMAGE_TAG)' "${VALUES_FILE}"

                            echo "Updated image tag:"
                            yq '.image.tag' "${VALUES_FILE}"
                        '''

                        withCredentials([
                            gitUsernamePassword(
                                credentialsId: env.GITOPS_CREDENTIALS,
                                gitToolName: 'Default'
                            )
                        ]) {
                            sh '''
                                set -eu

                                git config user.name "Jenkins CI"
                                git config user.email "jenkins@example.com"

                                git add "${VALUES_FILE}"

                                if git diff --cached --quiet; then
                                    echo "No GitOps changes detected."
                                else
                                    git commit -m "Deploy ${APP_NAME} image ${IMAGE_TAG}"

                                    git push origin "HEAD:${GITOPS_BRANCH}"
                                fi
                            '''
                        }
                    }
                }
            }
        }

        post {

            success {
                echo """
                =========================================
                PIPELINE SUCCESS
                Application: ${env.APP_NAME}
                Image: ${env.ECR_REPOSITORY}:${env.IMAGE_TAG}
                GitOps repository updated.
                =========================================
                """
            }

            failure {
                echo "PIPELINE FAILED for ${env.APP_NAME}"
            }

            always {
                echo "Pipeline execution completed."
            }
        }
    }
}