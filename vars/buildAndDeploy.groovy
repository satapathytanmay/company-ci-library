def call(Map config = [:]) {

    pipeline {

        agent any

        environment {
            AWS_REGION = 'ap-southeast-2'
        }

        stages {

            stage('Validate Configuration') {
                steps {
                    script {
                        if (!config.appName || !config.ecrRepository) {
                            error "appName and ecrRepository are required"
                        }

                        if (!config.gitOpsRepo ||
                            !config.gitOpsBranch ||
                            !config.gitOpsCredentialsId ||
                            !config.valuesFile) {
                            error "GitOps configuration is incomplete"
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
                        chmod +x mvnw
                        ./mvnw clean verify
                    '''
                }
            }

            stage('Get Image Tag') {
                steps {
                    script {

                        env.IMAGE_TAG = sh(
                            script: 'git rev-parse --short=12 HEAD',
                            returnStdout: true
                        ).trim()

                        if (!env.IMAGE_TAG) {
                            error "Could not retrieve Git commit SHA"
                        }

                        env.AWS_ACCOUNT_ID = sh(
                            script: 'aws sts get-caller-identity --query Account --output text',
                            returnStdout: true
                        ).trim()

                        env.ECR_REGISTRY =
                            "${env.AWS_ACCOUNT_ID}.dkr.ecr.${env.AWS_REGION}.amazonaws.com"

                        echo "Image Tag: ${env.IMAGE_TAG}"
                        echo "AWS Account: ${env.AWS_ACCOUNT_ID}"
                        echo "ECR Registry: ${env.ECR_REGISTRY}"
                    }
                }
            }

            stage('Build Docker Image') {
                steps {
                    sh '''
                        docker build \
                        -t ${ECR_REPOSITORY}:${IMAGE_TAG} .
                    '''
                }
            }

            stage('Login to ECR') {
                steps {
                    sh '''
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
                        docker tag \
                        ${ECR_REPOSITORY}:${IMAGE_TAG} \
                        ${ECR_REGISTRY}/${ECR_REPOSITORY}:${IMAGE_TAG}

                        docker push \
                        ${ECR_REGISTRY}/${ECR_REPOSITORY}:${IMAGE_TAG}
                    '''
                }
            }

            // NEW GITOPS STAGE

            stage('Update GitOps Repository') {
                steps {
                    dir('retail-gitops') {

                        // Clone GitOps repository
                        checkout([
                            $class: 'GitSCM',
                            branches: [[name: "*/${env.GITOPS_BRANCH}"]],
                            userRemoteConfigs: [[
                                url: env.GITOPS_REPO,
                                credentialsId: env.GITOPS_CREDENTIALS
                            ]]
                        ])

                        script {

                            // Update image tag in Helm values file
                            sh '''
                                set -eu

                                if ! command -v yq >/dev/null 2>&1; then
                                    echo "ERROR: yq version 4 is required"
                                    exit 1
                                fi

                                yq -i '.image.tag = strenv(IMAGE_TAG)' "${VALUES_FILE}"

                                echo "Updated image tag:"
                                yq '.image.tag' "${VALUES_FILE}"
                            '''

                            // Commit and push GitOps change
                            sh '''
                                git config user.name "Jenkins CI"
                                git config user.email "jenkins@example.com"

                                git add "${VALUES_FILE}"

                                if git diff --cached --quiet; then
                                    echo "No GitOps changes to commit"
                                else
                                    git commit -m "Deploy ${APP_NAME} image ${IMAGE_TAG}"
                                fi
                            '''

                            // Push using Jenkins credentials
                            withCredentials([
                                gitUsernamePassword(
                                    credentialsId: env.GITOPS_CREDENTIALS,
                                    gitToolName: 'Default'
                                )
                            ]) {
                                sh '''
                                    git push origin "HEAD:${GITOPS_BRANCH}"
                                '''
                            }
                        }
                    }
                }
            }
        }

        post {

            success {
                echo "Successfully pushed ${env.ECR_REPOSITORY}:${env.IMAGE_TAG} to ECR"
                echo "GitOps repository updated successfully."
            }

            failure {
                echo "Pipeline failed for ${env.APP_NAME}"
            }

            always {
                echo "Pipeline execution completed."
            }
        }
    }
}