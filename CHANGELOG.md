# Changelog

## v0.1

- First release: `withService` starts a service with Docker Compose, waits until it is ready and removes it after the block
- Logs of all containers on the page of the build, the last lines in the console if something fails
- Pulls private images with a login from the environment, the node does not stay logged in
