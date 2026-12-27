# Docker Service Plugin for Jenkins

Starts your service and what it needs with Docker Compose, runs the tests of a block against it, and removes everything
afterwards:

```groovy
withService(compose: 'docker-compose.test.yml', port: 8080, health: '/actuator/health') {
  sh 'curl --fail "$SERVICE_URL/orders"'
}
```

- **Waits until the service is ready**, not for a fixed time. If it ends while starting, the build fails at once.
- **Shows why:** the logs of all containers are on a page of the build. If something fails, the last lines are in the
  console, too.
- **Always cleans up:** containers, networks and volumes, also if the build is aborted
- **A free port** for every build, only reachable on the node itself
- **Survives a restart** of Jenkins, the containers keep running

![Logs of a service that did not start](docs/services.png)

The node needs Docker with the Compose plugin (`docker compose`, version 2).

## Usage

A Compose file with the service and its neighbors, here [LocalStack](https://www.localstack.cloud) and a dummy. It needs
no `ports`:

```yaml
services:
  app:
    image: ${IMAGE}
    environment:
      AWS_ENDPOINT_URL: http://localstack:4566
      PAYMENT_URL: http://payment:8080
    depends_on:
      localstack:
        condition: service_healthy
  localstack:
    image: localstack/localstack:3
  payment:
    image: 123456789012.dkr.ecr.eu-central-1.amazonaws.com/test/payment-dummy:1
```

```groovy
pipeline {
  agent none
  stages {
    stage('Image') {
      agent any
      steps {
        script { env.IMAGE = dockerBuild('shop/checkout').ref } // Docker Build Plugin
      }
    }
    stage('API tests') {
      agent any // can be another node, it pulls the image
      steps {
        registryLogin {
          withService(compose: 'docker-compose.test.yml', port: 8080, health: '/actuator/health', env: [IMAGE: env.IMAGE]) {
            apidogRun suite: '981', project: '373200', environment: '521846', envVars: [baseUrl: env.SERVICE_URL]
          }
        }
      }
    }
  }
}
```

| Parameter | |
|---|---|
| `compose` | Path of the Compose file in the workspace |
| `image` | Instead of `compose`, if the service needs nothing else |
| `service` | Name of the service under test in the Compose file. Default: `app` |
| `port` | Port of the service in its container |
| `health` | Path that answers with a status below 400 as soon as the service is ready |
| `env` | Variables for the Compose file. With `image`, those of the container |
| `timeout` | Seconds until everything has to be ready, without the time for downloads. Default: 120 |

In the block, there are these variables:

| Variable | |
|---|---|
| `SERVICE_URL` | Such as `http://127.0.0.1:32768` |
| `SERVICE_PORT` | The port on the node |
| `COMPOSE_PROJECT_NAME`, `COMPOSE_FILE` | So that `docker compose` means these containers, for example `sh 'docker compose exec -T localstack awslocal sqs create-queue --queue-name orders'` |

The step returns the value of its block.

## When is it ready?

- The service under test: when `health` answers. That replaces a health check in its image, which may come from a base
  image. Without `health`, that health check counts, and without both only that the container runs.
- All others: when their health check from the Compose file or the image is fine. Without one, when they run.
- Containers that only prepare something may end with code 0.

## Private images

Inside of `registryLogin` from the [Docker Build Plugin](https://github.com/Borsty/jenkins-docker-build), images of that
registry are pulled with its login. The node does not stay logged in. Other tools can do the same with the variables
`REGISTRY_HOST`, `REGISTRY_USERNAME` and `REGISTRY_PASSWORD`. If the node is logged in anyway, nothing of this is needed.

## Good to know

- Fixed `ports` or a `container_name` in the Compose file work, but only for one build per node at a time.
- Passwords from `withCredentials` around the step are hidden in the saved logs as well.
- The logs keep the last 50,000 lines per container and are deleted with the build.
- The node of the build has to be the one that runs Docker. An agent in a container that uses the Docker of its host
  does not reach the service at `127.0.0.1`.

## Installation

Download `docker-service.hpi` from the [releases](https://github.com/Borsty/jenkins-docker-service/releases) and upload
it in *Manage Jenkins » Plugins » Advanced settings*. Jenkins 2.541.3 or newer is needed.

## Development

`mvn verify` builds the plugin and runs the tests, which need no Docker. `mvn hpi:run` starts a Jenkins with the plugin.

## License

[MIT](LICENSE)
