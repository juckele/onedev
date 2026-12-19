# Project Instructions

Never modify generated translation files, including any `Translation_*.java`
files and files under
`server-core/src/main/java/io/onedev/server/web/translation/`. Translation
files are generated automatically.

Do not add tests for trivial or minor changes unless the user explicitly asks
for them.

When making changes, do not consider backward compatibility unless the user
explicitly asks for it.

Do not add migration logic for database data or build spec changes unless the
user explicitly asks for it.

Do not add automated tests for data or build spec migrations unless the user
explicitly asks for them.

Do not run Maven after changing files unless the user explicitly asks for it.

Avoid defensive coding. Rely on established contracts and invariants within the
codebase. Skip redundant null checks, guards, and fallback paths for states those
contracts rule out. Validate untrusted input at the boundary, handle expected
failures, and let unexpected failures surface. In migrations, access properties
directly when the source format guarantees their presence.

When adding a field to an existing class, place it with the other fields.
Place any getter or setter for that field with the existing getters and setters.

Prefer field injection over constructor injection wherever possible for
`@Singleton` services and Wicket components/pages.

**Service Permission Contract:** Public service methods that check a user's
permissions must accept the user's `Subject` instead of a `User` for those
checks. A `Subject` parameter signals permission checks; without one, the
method runs without permission checks. Internal methods may accept `User`
and leave authorization to their callers. Document any exception explicitly
on the method.

**Open Session in View:** A single Wicket request cycle is normally handled
within a single Hibernate session. OneDev opens the session at the start of
the request cycle and closes it afterwards.

**Hibernate Session Isolation:** Do not share Hibernate-loaded entity objects
across Hibernate sessions. For example, a project loaded by ID during Wicket
page initialization must not be reused in a link's `onClick` listener, which
runs in another request cycle and Hibernate session. Store the project ID
instead, and load the project again using that ID in the listener's session.

**Hibernate entity caches.** When derived data belongs to one entity and should
be reused within a Hibernate session, cache it lazily in a `transient` field
on that entity. Hibernate reuses the managed instance within the session, and
a new session loads an instance with an empty cache.

**Wicket Serialization Safety:** Wicket pages, behaviors, and components are
serialized to disk after a request is processed. Their serialized state must
not contain any Hibernate entities. Store Hibernate entities either in
`transient` fields or in detachable Wicket models, and detach those models
in the `onDetach()` method of the relevant page, behavior, or component.

Use the bean editor for settings UI whenever possible. Style UI appropriately
to look polished and consistent with other pages. Prefer existing CSS classes
from Bootstrap or `base.css` whenever possible.

Users may continue privileged work in an existing session after their
privileges are revoked. Revoked privileges must be denied in a new session.
Do not report continued access within the existing session as a security bug
or require immediate revocation within that session.

Run `./dev.sh prod` from repository root to start dev server if you want to 
do some tasks with the live instance. Make sure to stop it by running 
`./dev.sh stop` after tasks are finished.

## Deploying live `server-core` changes to a local Docker instance

When testing or running live changes against the local `onedev` Docker container
(image `onedev-local:latest`, build context `~/.config/onedev/`, data volume
mounted at `/opt/onedev`, HTTP on port `6610`) instead of `./dev.sh prod`:

1. Build the `server-core` jar (requires Maven and Java 21; pass `-o` once
   dependencies are cached):
   `mvn -Pce -pl server-core -am -DskipTests package`
2. Copy `server-core/target/io.onedev.server-core-<version>.jar` into
   `~/.config/onedev/`, rebuild the image so restarts keep it:
   `docker build -t onedev-local:latest "$HOME/.config/onedev"`
   and copy the same jar into the mounted volume (the running container loads
   from `/opt/onedev/lib/`):
   `docker cp "$HOME/.config/onedev/io.onedev.server-core-<version>.jar" onedev:/opt/onedev/lib/io.onedev.server-core-<version>.jar`
3. Restart the container and wait until `http://127.0.0.1:6610/` returns HTTP
   `200` or `302`:
   `docker restart onedev`

If your shell is not yet in the `docker` group session, wrap the `docker`
commands with `sg docker -c '...'`. Verify `/opt/onedev/lib/` and `/app/lib/`
carry the updated jar if you later recreate the container from
`onedev-local:latest`.

Do not commit hostnames, Tailscale addresses, or credentials into this file
(the GitHub mirror is public).
