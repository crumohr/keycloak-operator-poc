# ADR 0004 – Delegated clients that log users in

- **Status:** draft (design only, nothing implemented), revised after two reviews
- **Date:** 2026-10-01
- **Amends:** ADR 0003 (delegated service clients): a grant gains the
  mutable `userClients` block, for user clients loss of coverage deletes instead of disabling,
  every delegated client may define client roles under the name rule of decision 6, and the role
  scope mappings of ADR 0003 decision 3 become the union of decision 5
- **Base:** the fork

## Context

1. **ADR 0003 delegates service clients only.** A delegated client uses the `SERVICE_ACCOUNT` flow,
   so it never sees a user. Most applications also need the opposite: a web application or a
   single-page app that logs users in through Keycloak.
2. **A user-facing client reaches beyond the team's own client** in four ways that a service client
   does not:
   - **User roles in tokens.** Clients created through the classic API or the console have *Full
     Scope Allowed* on, so "every access token [contains] all roles held by the authenticated user"
     (`docs/documentation/server_admin/topics/clients/client-policies.adoc:250`), and a team's app
     would receive tokens that other teams' APIs accept on that user's behalf. Clients created through
     Admin API v2 happen to have it off today (`realm.addClient` leaves the model default, and the v2
     representation has no such field); nothing guarantees that, so the operator still verifies it.
   - **Long-lived tokens.** A new client gets the realm's optional client scope `offline_access`,
     which maps the `offline_access` role (`server-spi-private/.../DefaultClientScopes.java:48`); with
     it, the app can obtain an offline token that stays valid after the user logs out.
   - **Flows that leak more than a code.** Direct Grant hands the client the user's password
     (`docs/documentation/server_admin/topics/sso-protocols/con-oidc-auth-flows.adoc:62-66`); Implicit
     returns tokens in the redirect URL; Device, CIBA and Token Exchange each need their own policy.
   - **Redirects and names that mislead.** A redirect URI on any domain can collect authorization
     codes behind the real Keycloak login page, and a free display name can pose as another service.

   Admin API v2 can configure none of the settings that govern this: it exposes neither
   `fullScopeAllowed` nor PKCE, client scopes or scope mappings
   (`BaseClientRepresentation.java`, `OIDCClientRepresentation.java`).
3. **Client policies do not help through Admin API v2.** Keycloak's realm client policies have the
   right executors (`full-scope-disabled`, `pkce-enforcer`, `reject-implicit-grant`,
   `secure-redirect-uris-enforcer`), and Admin API v2 triggers them on create and update. But it runs
   them on a temporary classic representation (`rest/admin-v2/services/.../ClientResourceTypeProvider.java:192-200`,
   `getProposedOldRepresentation` at `:452-467`, referring to [keycloak#47576](https://github.com/keycloak/keycloak/issues/47576)) and then builds the
   stored client from its own v2 representation (`schema.populate`, `:211`); `setupClientDefaults`
   copies neither `fullScopeAllowed` nor the PKCE setting (`OIDCLoginProtocolFactory.java:733-760`).
   The executors' changes were therefore lost for clients written through Admin API v2. The fork's
   first commit, "Admin v2: persist client policy changes to created and updated clients", fixes
   this upstream bug: it applies exactly the fields the executors changed to the stored client.
4. **With full scope off, a token carries the client's own roles and what its client scopes map.**
   Keycloak always adds "Client roles of this client itself", then the roles mapped by the client's
   scope mappings and client scopes, intersected with the user's roles
   (`services/.../protocol/oidc/TokenManager.java:572-603`). So the token is bounded by the client's
   own roles and its role scope mappings once no assigned client scope maps roles; ADR 0003 sets
   those scope mappings to the granted roles the CR requests.

## Decision

The grant of ADR 0003 gets one optional block; the client CR uses fields it already has:

```yaml
# Platform team: ADR 0003's grant, plus where this team's apps may send users
apiVersion: k8s.keycloak.org/v2alpha1
kind: KeycloakClientGrant
metadata:
  name: orders
  namespace: keycloak
spec:
  namespace: orders
  realm: platform
  serviceAccountRoles: [orders-reader]
  userClients:
    origins: ["https://orders.example.com"]   # exact HTTPS origins, no wildcards
---
# Application team: a web application that logs users in
apiVersion: k8s.keycloak.org/v2alpha1
kind: KeycloakOIDCClient
metadata:
  name: web
  namespace: orders
spec:
  client:
    loginFlows: [STANDARD]
    redirectUris: ["https://orders.example.com/callback"]
    webOrigins: ["https://orders.example.com"]
    roles: [viewer, editor]                     # this client's own roles
    auth:
      method: client-secret
      secretRef: { name: orders-web-oidc }      # omit auth for a public single-page app
```

1. **`userClients` amends ADR 0003's grant.** Only a grant with a `userClients` block allows
   delegated CRs in its namespace to log users in, and only then are `redirectUris`, `webOrigins` and
   `appUrl` accepted. `userClients` and its `origins` are mutable, like `serviceAccountRoles`; the rest
   of the grant stays immutable. Everything else of ADR 0003 holds: realm, Keycloak CR and identity
   provider from the grant, the derived clientId, the ledger. The refusal of realms with
   role-carrying default groups applies to a user client only if it also enables `SERVICE_ACCOUNT`,
   because only then Keycloak creates a service-account user.
2. **Only the authorization code flow.** A delegated user client may use `STANDARD`, optionally
   together with `SERVICE_ACCOUNT`. `IMPLICIT`, `DIRECT_GRANT`, `DEVICE`, `CIBA` and `TOKEN_EXCHANGE`
   are refused. Confidential clients authenticate as in ADR 0003; a public client (no `auth`, for a
   single-page app) is allowed, because PKCE is enforced (decision 4).
3. **Redirects and names point only at the team.** Every redirect URI and the `appUrl` must be an
   absolute HTTPS URL whose origin is on the grant's `origins`; every web origin must be on that
   list. No `*`, no relative or custom-scheme URIs in the first version. A delegated CR sets no
   `displayName`: Keycloak then shows the clientId (`orders_web`), which names the team's namespace.
   These are the limits on the team's own client that protect someone else: the realm's users.
4. **The operator shapes the token of its own client, and verifies it.** Admin API v2 cannot set
   these settings, and a realm policy's changes reach a v2-written client only with the fork's first
   commit (context 3), which the platform team should not have to depend on. So the operator sets them
   itself on its own delegated user client, by UUID, through the classic Admin REST API (v1), each
   call marked in the code as planned to move to Admin API v2:
   - `fullScopeAllowed` false (already the case for v2-created clients today; written explicitly so
     the guarantee does not rest on a default);
   - PKCE code challenge method `S256`;
   - it removes from the client every assigned default or optional client scope that maps a role,
     which removes `offline_access`; the claims of the remaining scopes (for example `profile`,
     `email`) are the platform team's decision about what apps learn about users.

   After each write it reads the client back and checks exactly those three settings; if one does not
   hold, it deletes the client by UUID and reports why. The platform team needs no realm setting for
   this. A realm client policy with the four executors remains useful against writes in the admin
   console, as defence in depth.
5. **The app's own roles, its granted roles and consented roles, nothing else from the user.**
   Given decision 4, a user token for the delegated client carries, each only if the user holds it:
   the client's own roles (`roles` in the CR), the granted realm roles the CR requests, and other
   clients' roles their owners consented to (decision 8); plus the claims of its remaining client
   scopes. It carries no other realm role, no other client's role and no offline token.
   **One set of role scope mappings.** The operator keeps the client's role scope mappings equal to
   the union of the requested granted realm roles and the consented client roles of decision 8, as a
   single writer; this amends ADR 0003 decision 3, where the set is the requested granted roles
   only. Assigning the app's
   roles to users stays with whoever administers users in the realm (groups, an identity provider
   mapper, the admin console); delegating that is out of scope.
6. **Client role names stay unambiguous.** ADR 0003 forbids client roles for service clients,
   because Admin API v2 resolves `serviceAccountRoles` by name, client roles first
   (`ClientResourceTypeProvider.java:539`). This ADR lifts the ban for every delegated client, user
   or service client: it may define `roles`, whose names must differ from its own
   `serviceAccountRoles`. That is enough: Admin API v2 resolves and keeps service-account mappings
   only for the names in `serviceAccountRoles` (`ClientResourceTypeProvider.java:535-571`), which are
   grant-approved realm roles, and the classic API maps scope roles by ID
   (`ScopeMappedResource.java:228`, `ScopeMappedClientResource.java:165`). The operator treats an
   overlap like any other refused spec. A service client needs roles of its own when
   other clients' user tokens are to carry them (decision 8).
7. **A user client without a service account still names its granted realm roles in
   `serviceAccountRoles`.** Admin API v2 rejects `serviceAccountRoles` without the `SERVICE_ACCOUNT`
   flow (`ServiceAccountRolesRequireFlowValidator.java:16`), so for a `STANDARD`-only client the
   operator validates the list against the grant, uses it for the role scope mappings only, and
   leaves it out of the Admin API v2 payload.
   **One client can serve users and call other services.** An application that logs users in and
   also calls other services as itself uses one delegated client with
   `loginFlows: [STANDARD, SERVICE_ACCOUNT]` and `serviceAccountRoles` from the grant. Its service
   account holds the granted roles, and ADR 0003's role scope mappings keep them in its
   client-credentials tokens although full scope is off; its user tokens follow decision 5. Its
   service account is created, so the default-group check of ADR 0003 applies.

   ```yaml
   spec:
     client:
       loginFlows: [STANDARD, SERVICE_ACCOUNT]
       redirectUris: ["https://orders.example.com/callback"]
       roles: [viewer, editor]
       serviceAccountRoles: [orders-reader]
       auth:
         method: federated-jwt
         serviceAccountRef: { name: web }
   ```
8. **Another team's roles in a user token, with that team's consent.** An app that calls service B
   on the user's behalf needs B's client roles in its user tokens, and B decides by them. With full
   scope off, B's roles reach the app's token only through the app's role scope mappings, and
   Keycloak still intersects them with the user's own roles (`TokenManager.java:600`), so the app
   never carries more than the user would get at B directly; the default `roles` client scope then
   puts B into `aud`. A token with B's roles is a key to B for whoever holds it, so B decides which
   other clients may carry them, and the consumer asks:

   ```yaml
   # Service B (team billing): who may carry its roles
   kind: KeycloakOIDCClient
   metadata: { name: api, namespace: billing }
   spec:
     client:
       roles: [invoice-reader, invoice-writer]
       roleConsumers:
         - client: { namespace: orders, name: web }
           roles: [invoice-reader]                     # omit roles: all of B's roles
         - client: { namespace: accounting, name: ui }
   ---
   # App A (team orders): asks for them
   kind: KeycloakOIDCClient
   metadata: { name: web, namespace: orders }
   spec:
     client:
       loginFlows: [STANDARD]
       clientRoleScopes:
         - client: { namespace: billing, name: api }
           roles: [invoice-reader]
   ```

   - `roleConsumers` lists clients as object references (`namespace` defaults to the CR's own) or
     `anyClient: true` for every delegated client of the realm; `roles` is optional and means all of
     B's roles. Without `roleConsumers`, nobody else may carry B's roles. There are no patterns: a
     namespace is trusted by listing its clients, so a new client there gets nothing silently.
   - The operator adds B's role to A's role scope mappings only while both sides say so and both
     clients are delegated clients of the same realm on the same Keycloak instance: their grants must
     carry the same pinned Keycloak CR UID and the same realm, for explicit references and for
     `anyClient` alike. When either withdraws, it removes the mapping.
   - B's consent is a dependency of A: any change to B's `roles` or `roleConsumers`, B's deletion or
     its grant's loss of coverage requeues every consumer, and the scope reconciliation of A runs
     regardless of A's unchanged spec hash and independently of unrelated errors in A's spec, so a
     withdrawal always takes effect. B's status is rebuilt from the mappings the operator confirmed
     in Keycloak, so a failed status write is repaired on the next reconciliation.
     That is no loss of coverage for A: its tokens simply stop carrying B's role, existing access
     tokens until they expire.
   - Only user tokens carry B's roles. A's service account holds realm roles from the grant only, so
     its client-credentials tokens never contain B's roles.
   - The operator writes these scope mappings through the classic Admin REST API, like ADR 0003's,
     marked in the code as planned to move to Admin API v2.
   - **B sees who uses its roles, in its status.** The operator records every consumer it has mapped
     in B's CR status, so B sees them even with `anyClient: true`; A's status shows which of its
     requests are granted or still waiting for B. The spec stays as Git has it: the operator never
     writes it, and Argo CD ignores the status of custom resources by default
     (`resource.compareoptions`, `ignoreResourceStatusField`; the default of the Argo CD version in
     use should be checked).

     ```yaml
     status:
       roleConsumers:
         - client: { namespace: orders, name: web }
           clientId: orders_web
           roles: [invoice-reader]
     ```

     **Limitation:** the status lists only consumers the operator mapped. Keycloak admins can map
     B's roles into any client's scope in the console, and Keycloak has no reverse lookup ("which
     clients have B's roles in their scope") short of reading every client's scope mappings, so those
     mappings do not appear. The status also shows who *may* carry B's roles, not who obtained a
     token with them: Keycloak's events record token issuance per client, not the roles inside.
9. **For user clients, loss of coverage deletes.** Disabling a client stops new tokens but leaves its
   users' sessions in Keycloak, which a later re-enable would make useful again. So when a user
   client is no longer covered (an origin it uses or `userClients` is removed, a role leaves the
   grant, the grant or namespace goes away), the operator deletes it by UUID, which ends its
   sessions, and drops its ledger entry. When coverage returns, the next reconciliation creates the
   client anew and its users log in again. The delay before revocation takes effect is the realm's
   access-token lifespan, as in ADR 0003.

## Consequences

- The platform team adds one line per team (the origins) and needs no realm configuration. The
  application team writes the client CR it would write anyway: flows, redirect URIs, web origins,
  its own roles, its credentials.
- A delegated app receives only the user's roles it is entitled to (its own, granted, consented),
  cannot obtain an offline token or a user's password, cannot redirect users outside its granted
  origins, and cannot pose under another name. Its tokens carry its own `azp`; another service's
  audience appears only when that service consented to its roles (decision 8), so APIs that check
  the audience reject everything else.
- Every user of the realm can log in to every delegated app in it and is shown no consent screen
  (Admin API v2 does not expose `consentRequired`). Which realm, and which claims in its client
  scopes, is the platform team's decision about what apps may learn about which users.
- Restoring coverage after a loss forces the app's users to log in again, because the client is
  created anew.
- The operator reads clients and realm metadata, and writes role scope mappings, `fullScopeAllowed`,
  PKCE and the client-scope assignment of its own clients, through the classic Admin REST API, in
  addition to writing through Admin API v2; the code marks these calls as planned to move to v2.

## Later extensions (not in the first version)

- **Admin API v2 fields** for `fullScopeAllowed`, PKCE, client scopes, scope mappings and
  `consentRequired`, and Admin API v2 persisting client-policy changes (context 3), so the operator
  needs no classic API.
- **Offline access, and token exchange** for service chains (an app exchanges a user token for one
  with another service's audience), each with its own approval.
- **Custom-scheme and loopback redirect URIs** for native apps, under the OAuth 2.1 rules
  (`secure-redirect-uris-enforcer` supports them).
- **A display name the grant approves**, and restricting which users may log in to a delegated app
  or delegating the assignment of its roles.

## Rejected alternatives

- **A realm client policy as the only enforcement:** its changes are lost for clients written
  through Admin API v2 (context 3), and it would make every realm with delegated apps depend on a
  platform configuration step.
- **A grant-level allowlist of client scopes or user roles:** with full scope off and role-free
  scopes nothing beyond the client's own roles and its granted roles reaches the token, so the
  grant's existing role list is the allowlist.
- **Two clients for an app that serves users and calls services** (`STANDARD` only and
  `SERVICE_ACCOUNT` only): works, but is one more client to manage for no gained guarantee.
- **Client role names that must differ from every realm role:** a realm-wide naming rule and a
  realm-role scan on every reconciliation, for no guarantee beyond decision 6's.
- **Disabling instead of deleting on loss of coverage:** keeps the users' sessions alive for a
  later re-enable.
- **Restricting display names:** dropping the field is simpler than approving names.
- **Wildcard or pattern origins:** overlapping patterns again (ADR 0003, Rejected alternatives).
- **Any client may carry any other client's roles, without B's consent:** the user never gets more
  than they hold, but every app in the realm could then act on every user's behalf at every service,
  and a compromise of any app would yield tokens for all of them. B's consent keeps that blast
  radius B's decision; `anyClient: true` is one line for a B that does not mind.
- **Namespace patterns in `roleConsumers`** (`orders/*`): patterns again, and a new client in that
  namespace would get B's roles without B noticing.
- **String references (`orders/web`) in the CRD:** Kubernetes API conventions use object references,
  as `serviceAccountRef` already does; the slash form stays for prose and status messages.
- **Writing the actual consumers back into B's spec:** GitOps owns the spec; Argo CD would show the
  CR out of sync and revert it.

## Open questions

1. Does a later Admin API v2 update of the client keep the settings the operator wrote through the
   classic API (`fullScopeAllowed`, PKCE, the removed client scopes)? The read-back after every write
   catches it either way, at the cost of a deleted client; a test should settle it (UNVERIFIED).
2. A test against a real realm should confirm the token contents of decision 5, including
   `offline_access` being unavailable once the scope is removed from the client.
3. Should upstream fix Admin API v2's handling of client-policy changes (context 3) and add the
   missing fields first, so that the operator never needs the classic API?
