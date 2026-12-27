# azure.containers.list - List containers

Lists the containers a profile's credentials can see in its storage account.

- Credentials made for a single container (a container SAS, a role on one container)
  may not list containers at all. For a profile tied to a container, the result then
  holds just that container and a `note` says so; for any other profile the call
  fails with "Access denied" - ask the user which container to use.
