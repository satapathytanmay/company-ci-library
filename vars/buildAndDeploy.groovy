def call(Map config = [:]) {

    pipeline {

        agent any

        options {
            disableConcurrentBuilds()
        }

        environment {
            AWS_REGION = 'ap-southeast-2'
        }

        stages {

            // 1. Validate Configuration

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
                        echo "Values File: ${env.VALUES_FILE}"
                    }
                }
            }

            // 2. Checkout Application Repository

            stage('Checkout') {
                steps {
                    checkout scm
                }
            }

            // 3. Build and Test

            stage('Build and Test') {
                steps {
                    sh '''
                        chmod +x mvnw
                        ./mvnw clean verify
                    '''
                }
            }

            // 4. Generate Image Tag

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

            // 5. Build Docker Image

            stage('Build Docker Image') {
                steps {
                    sh '''
                        docker build \
                        -t ${ECR_REPOSITORY}:${IMAGE_TAG} .
                    '''
                }
            }

            // 6. Login to ECR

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

            // 7. Push Image to ECR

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

            // 8. Update GitOps Repository

            stage('Update GitOps Repository') {
                steps {

                    dir('retail-gitops') {

                        // Checkout GitOps repository

                        checkout([
                            $class: 'GitSCM',

                            branches: [[
                                name: "*/${env.GITOPS_BRANCH}"
                            ]],

                            userRemoteConfigs: [[
                                url: env.GITOPS_REPO,
                                credentialsId: env.GITOPS_CREDENTIALS
                            ]]
                        ])

                        script {

                            // Update image tag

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

                            // Commit and push changes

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
                                        echo "No GitOps changes to commit"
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
        }

        // 9. Post-build Actions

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