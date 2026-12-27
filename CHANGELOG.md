# Changelog

## v0.2

- Pipeline Graph View: shows why a service did not start, and `withService` while it waits for the service
- Works as the first step on a new node, where the workspace does not exist yet
- Removes the containers also if the block deletes the workspace

## v0.1

- First release: `withService` starts a service with Docker Compose, waits until it is ready and removes it after the block
- Logs of all containers on the page of the build, the last lines in the console if something fails
- Pulls private images with a login from the environment, the node does not stay logged in
