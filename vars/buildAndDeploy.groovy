
def call(Map config = [:]) {

    pipeline {

        agent any

        // environment {
        //     AWS_REGION      = 'ap-southeast-2'
        //     AWS_ACCOUNT_ID  = ''
        //     ECR_REGISTRY    = ''
        //     ECR_REPOSITORY  = ''
        //     IMAGE_TAG       = ''
        //     APP_NAME        = ''
        // }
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

                        env.APP_NAME = config.appName
                        env.ECR_REPOSITORY = config.ecrRepository

                        echo "Application: ${env.APP_NAME}"
                        echo "ECR Repository: ${env.ECR_REPOSITORY}"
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
                            error "IMAGE_TAG is empty. Could not retrieve Git commit SHA."
                        }

                        env.AWS_ACCOUNT_ID = sh(
                            script: 'aws sts get-caller-identity --query Account --output text',
                            returnStdout: true
                        ).trim()

                        env.ECR_REGISTRY = "${env.AWS_ACCOUNT_ID}.dkr.ecr.${env.AWS_REGION}.amazonaws.com"

                        echo "Generated Image Tag: ${env.IMAGE_TAG}"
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
        }

        post {

            success {
                echo "Successfully pushed ${env.ECR_REPOSITORY}:${env.IMAGE_TAG} to ECR"
            }

            failure {
                echo "CI pipeline failed for ${env.APP_NAME}"
            }

            always {
                echo "Pipeline execution completed."
            }
        }
    }
}
