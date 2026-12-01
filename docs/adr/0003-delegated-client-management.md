# ADR 0003 – Application teams manage their own service clients, within a platform grant

- **Status:** proposed (design only, nothing implemented; a follow-up to the fork commits).
  Fourth draft, 2026-10-01, after three reviews; amended by ADR 0004 for user clients.
- **Date:** 2026-09-30
- **Base:** the fork (ADR 0001, ADR 0002 with Amendments 1 and 2)
- **Evidence:** upstream PR
  [keycloak/keycloak#45316](https://github.com/keycloak/keycloak/pull/45316), issues
  [#44613](https://github.com/keycloak/keycloak/issues/44613) and
  [#52630](https://github.com/keycloak/keycloak/issues/52630)

## Context

1. **Today a client CR must live next to its Keycloak CR.** The operator resolves `keycloakCRName`
   in the client CR's own namespace (`KeycloakClientBaseController.java:177-178`) and watches only
   its own namespace (`operator/pom.xml:25`). Every application's client is written by the
   platform team or by someone it trusts in the Keycloak namespace.
2. **What a client CR author can do today.** Reading Keycloak's Secrets is no longer possible
   (referenced Secrets must carry the `operator.keycloak.org/kind` label,
   `KeycloakOIDCClientController.java:140`), and Admin API v2 manages clients only. Three paths
   remain, all through the operator's admin credentials (a service client of the `master` realm,
   normally with full admin rights):
   - **Roles:** a CR chooses any realm (`spec.realm`) and any realm role for its service account;
     the server checks the mapping only against the operator's permissions
     (`rest/admin-v2/services/.../ClientResourceTypeProvider.java:564-567`). A CR in realm `master`
     with `serviceAccountRoles: [admin]` and its own secret yields a full Keycloak admin (derived
     from the code; not reproduced on a cluster).
   - **Takeover:** a non-federated CR named like an existing client overwrites it.
   - **User tokens:** a client with a browser or password flow receives tokens of the realm's users;
     *Full Scope Allowed* is on by default, so they carry every role the user holds
     (`docs/documentation/server_admin/topics/clients/client-policies.adoc:250`), and Admin API v2
     does not expose that setting (`BaseClientRepresentation.java`, `OIDCClientRepresentation.java`).
     Direct Grant even hands the client the user's password
     (`docs/documentation/server_admin/topics/sso-protocols/con-oidc-auth-flows.adoc:62-66`).
3. **Upstream named the direction and deferred it.** In the review of #45316 (January 2026) the
   maintainers called "separate namespaces per Client admin" the proper solution and deferred it.
4. **The goal is a small surface for both teams**, starting with the case this PoC is about:
   workloads that authenticate as themselves (service-to-service). The platform team states once per
   team which realm and which realm roles it may use; the application team writes its client CR like
   any other Kubernetes resource.

## Decision

Two objects:

```yaml
# Platform team, once per application namespace, in the operator's namespace
apiVersion: k8s.keycloak.org/v2alpha1
kind: KeycloakClientGrant
metadata:
  name: orders
  namespace: keycloak
spec:
  namespace: orders
  realm: platform
  serviceAccountRoles: [orders-reader]   # optional, default: none
---
# Application team, in its own namespace
apiVersion: k8s.keycloak.org/v2alpha1
kind: KeycloakOIDCClient
metadata:
  name: api
  namespace: orders
spec:
  client:
    serviceAccountRoles: [orders-reader]
    auth:
      method: federated-jwt
      serviceAccountRef: { name: api }
```

1. **Delegated clients are service clients only.** A delegated CR may use the `SERVICE_ACCOUNT`
   login flow only; an omitted `loginFlows` means exactly `SERVICE_ACCOUNT`, any other flow is
   refused. It receives no user tokens, so the grant does not need to reason about users or scopes.
   A delegated CR with a non-empty `redirectUris` or `webOrigins` is refused, so nothing dormant is
   stored that a later user flow could activate. User-facing clients are ADR 0004.
2. **The grant decides where, and cannot be moved.** Grants live in the operator's namespace, the
   one of the Keycloak CR. A grant names one application namespace and one realm; its Keycloak CR is
   the one in that namespace (`keycloakCRName` only when there are several). `namespace`, `realm` and
   `keycloakCRName` are immutable, and the operator pins the Keycloak CR's UID in the grant's status:
   a Keycloak CR deleted and created again under the same name is not used while the grant has
   applied clients, and the grant reports the conflict. Only `serviceAccountRoles` may change. There is at most one grant
   per application namespace; a second one is refused, both of them. A delegated CR takes realm and
   Keycloak CR from that grant: `spec.realm` and `spec.keycloakCRName` become optional in the CRD,
   remain required (by the controller) in the operator's namespace, and in an application namespace
   are refused when they differ from the grant.
3. **The grant decides which roles.** A delegated CR's `serviceAccountRoles` must be a subset of the
   grant's list, and a delegated CR defines no client roles of its own (`roles` is refused; ADR 0004,
   decision 6, lifts this under a name rule). The
   operator refuses a grant whose list names a role that does not exist or is a composite
   (`RoleModel.java:116,126`), checked on every reconciliation, because a composite carries other
   roles transitively. Without client roles of its own, every name resolves to the realm role the
   grant approved (ADR 0004, decision 5, extends this set by consented client roles of other
   clients); Admin API v2 matches and removes mappings by name
   (`ClientResourceTypeProvider.java:539-571`), which is then unambiguous, and it also removes the
   realm's default role, which Keycloak first gives every service account, because it is not in the
   requested set (`:553`). A role that becomes composite or disappears later is a loss of coverage
   (decision 6).
   **Default groups bypass the list.** Keycloak puts every new service account into the realm's
   default groups (`JpaUserProvider.java:141-145`, via `ClientManager.java:160-165`), and their roles
   reach the token (`RoleUtils.java:237`). Admin API v2 does not touch group membership. The operator
   therefore refuses a grant for a realm whose default groups carry any role mapping, checked on
   every reconciliation like the composites.
   **The same roles are the client's role scope.** The operator also sets the client's role scope
   mappings to exactly its `serviceAccountRoles`, and removes any other. Clients created through
   Admin API v2 have *Full Scope Allowed* off today (the model default; the v2 representation has no
   such field), and with it off Keycloak keeps in every token of the client, the service account's
   own included, only the roles its scope mappings allow (`TokenManager.java:572-603`, used for client credentials through
   `DefaultClientSessionContext.java:321`). Without the scope mappings a granted role would be held by
   the service account but missing from its token. This is the direction Keycloak itself documents:
   the full-scope switch is deprecated in favour of explicit role scope mappings
   (`docs/documentation/server_admin/topics/roles-groups/con-role-scope-mappings.adoc`).
   **Classic Admin REST API, for now.** Admin API v2 exposes neither realm metadata (roles, default
   groups) nor role scope mappings. The operator reads the metadata and writes the scope mappings of
   its own delegated clients through the classic Admin REST API (v1), nothing else there. The code
   that does so states that it moves to Admin API v2 once v2 offers these fields; that move is
   planned (Later extensions).
4. **The clientId is derived: `<namespace>_<name>`** (`orders_api`), immutable. Namespace names
   (DNS-1123 labels) and object names (DNS-1123 subdomains) cannot contain `_`, so the pair is
   unambiguous and no two delegated CRs can ever share a clientId. `-` would collide (`billing` +
   `reports-api`, `billing-reports` + `api`); `:` breaks `client_secret_basic`, which splits at the
   first `:` (`core/.../BasicAuthHelper.java:54-57`). Longer than 255 characters is refused
   (`DefaultClientValidationProvider.java:257-262`, `BaseClientRepresentation.java:50-53`). A
   delegated CR never adopts an existing client, whatever its auth method: if a client with its
   clientId already exists, nothing is written and the CR reports the conflict.
5. **The auth method is the team's own business, the issuer is not.** `federated-jwt` with a
   ServiceAccount of the CR's own namespace (subject `system:serviceaccount:<namespace>:<name>`,
   derived; the operator does not read the ServiceAccount) and the realm's Kubernetes identity
   provider: if the realm has exactly one identity provider of type Kubernetes, the operator uses
   it; if it has several, the grant must name one in `identityProvider`, otherwise the grant is
   refused. The application team never names an identity provider.
   Keycloak finds the client for an assertion by issuer alias and subject
   (`DefaultClientAssertionStrategy.java:25-40`), and the subject contains only namespace and name,
   which another cluster can repeat. A team that could pick the alias could bind its client to a
   cluster where someone else runs `orders/api`, so the alias comes from the realm or the grant,
   and a CR that names one is refused. Only the Kubernetes type fits: Keycloak also accepts client
   assertions from SPIFFE and generic OIDC providers, but only the Kubernetes provider issues the
   subject `system:serviceaccount:<namespace>:<name>`. A second Kubernetes provider added to the
   realm later makes every grant without `identityProvider` refused until it names one, so no client
   switches cluster silently. `client-secret` with a `secretRef` in the CR's own namespace (the
   Secret still needs the `operator.keycloak.org/kind` label), or any other method Admin API v2
   can configure (it drops `auth.certificate` today, so `client-jwt` is not usable yet). There is no consent
   annotation within one namespace: whoever can create Pods there can run them as any ServiceAccount
   there, so the namespace is the trust boundary (README, Known limitations). This assumes one team
   per namespace; teams that share a namespace must not use delegation. The consent annotation of
   ADR 0002 stays for the existing path, a client CR in the operator's namespace that references a
   ServiceAccount of another namespace.
6. **The grant records what it covers and revokes it.** The grant's status holds the application
   namespace's UID and the Keycloak CR's UID, both pinned on first reconciliation, and one entry per
   client (CR name and UID, clientId, Keycloak UUID). The lifecycle, in order:
   - The grant reconciler adds its finalizer and pins both UIDs before it activates the namespace for
     the OIDC controller.
   - The client reconciler writes the entry (CR, clientId) into the grant's status before it creates
     the client, and adds the UUID afterwards. Every write uses the status's resource version
     (optimistic concurrency), so concurrent reconciliations cannot overwrite each other's entries.
     An entry without a UUID is resolved by the derived clientId, which only this CR can have.
   - **Loss of coverage disables:** a role leaves the grant, becomes composite or disappears, or a
     default group gains a role. The client is disabled by UUID and re-enabled when coverage returns
     (the CR's error state forces the re-apply).
   - **End of delegation deletes:** the grant or the application namespace is deleted, or the
     namespace UID changes. The client is deleted by UUID, then its entry is dropped, so a namespace
     created again starts clean instead of hitting its own disabled client. Delegated CRs in a deleted
     namespace release their finalizers at once, because their entries carry the obligation.
   - The grant keeps its finalizer, and the OIDC controller keeps watching the namespace, until no
     entry and no delegated CR with the operator's finalizer remains. While Keycloak or the Admin API
     v2 feature is unavailable, both wait and retry.
   - The grant reconciler watches the application namespaces (`list`, `watch` on `namespaces`) and
     requeues every client CR of a grant when the grant changes.
   - A CR deleted normally deletes its client as today.
7. **Revocation is bounded by token lifetime.** A disabled client gets no new tokens, but an access
   token issued before stays valid until it expires (`con-audience.adoc:198`). The realm's
   access-token lifespan is therefore the maximum delay; for service clients, which get no refresh
   token, that is the whole delay. Realms whose granted roles protect sensitive APIs should keep it
   short.
8. **Only the OIDC controller is delegated.** The grants decide which namespaces the OIDC client
   controller watches, changed at runtime (JOSDK 5.5 `RegisteredController`, `NamespaceChangeable`).
   Application teams get write access to `KeycloakOIDCClient` only, never to `KeycloakSAMLClient`.
   The SAML client controller never resolves grants; under the cluster-wide install profile, which
   watches all namespaces (`operator/pom.xml:452`), it refuses a `KeycloakSAMLClient` in a namespace
   that a grant names.
9. **RBAC stays small.** The operator gets, in its own namespace, `get`, `list`, `watch` and
   `patch` on grants (the finalizer lives in `metadata.finalizers` of the main resource) and
   `update`/`patch` on their `/status`; cluster-wide, `get`, `list`, `watch` and `patch` on
   `KeycloakOIDCClient` and `update`/`patch` on its `/status` (the set of watched namespaces is
   dynamic, so a namespaced role per team would need the platform to create one), and
   `get`, `list`, `watch` on `namespaces`; no cluster-wide access to Secrets, Pods or ServiceAccounts. A new ClusterRole
   `keycloak-operator-secret-reader` with `get` on `secrets` is bound by a team in its own namespace
   if it uses `secretRef`. Application teams get client CR permissions in their namespace only, and
   no permission on `/status` or on grants.
10. **Realm checks run on a fixed interval.** The composite and default-group checks of decision 3
    and the coverage of decision 6 must notice realm changes that no Kubernetes event announces. The
    operator therefore re-checks every active grant and every delegated client on its client poll
    interval (60 s by default, `5 s` in this PoC's deployment), whatever the auth method and even
    with an unchanged spec hash; a realm change takes effect within one interval.
11. **The CRD lets the grant supply the identity provider.** Today's CRD rule requires
    `identityProvider` with `federated-jwt` at admission
    (`KeycloakOIDCClientRepresentation.java:23`), which a delegated CR must omit. The rule is relaxed
    to require only `serviceAccountRef`; the controller keeps requiring `identityProvider` for client
    CRs in the operator's namespace, and for delegated CRs it injects the alias decision 5 selects
    before it builds the Admin API v2 payload.
12. **A cap is the platform's choice.** The platform team can limit clients per namespace with a
    `ResourceQuota` (`count/keycloakoidcclients.k8s.keycloak.org`); the default `admin` and `edit`
    roles cannot change quotas.
13. **The existing path is unchanged.** Client CRs in the operator's namespace work as today, for
    trusted client admins, with every login flow.

## Consequences

- The platform team writes three lines per team (namespace, realm, and the roles if any; the
  identity provider only when the realm trusts several clusters) and
  never touches a client; per realm it keeps the default groups free of roles. The application team
  writes a client CR with a ServiceAccount reference and the roles it needs, nothing else.
- An application team cannot choose another realm, Keycloak instance or issuer, give its service
  account a realm role the grant does not list, receive user tokens, or reach a client it did not
  create.
- The operator reads realm metadata (roles, default groups) and writes the role scope mappings of
  its delegated clients through the classic Admin REST API, in addition to writing through Admin API
  v2; the code marks every such call as planned to move to v2.
- The clientId `orders_api` and the service-account user `service-account-orders_api`
  (`ClientManager.java:165`) are visible in the admin console; nothing user-facing shows them.
- Remaining races, until Admin API v2 offers create-if-absent and a UUID-conditional delete
  (`ClientApi.java:38-46`, `:70-76`): a client the platform team creates by hand under a delegated
  `<namespace>_` name between the operator's check and its write can still be overwritten, and a
  delete keeps the read-then-delete window of ADR 0002. Platform-managed clients should not use `_`.

## Later extensions (not in the first version)

- **User-facing delegated clients:** ADR 0004 (draft).
- **Several grants per namespace**, migrating existing clients by a one-time adoption, SAML
  delegation, and the two Admin API v2 server features named above.
- **Admin API v2 for realm metadata and role scope mappings**, so the operator no longer needs the
  classic Admin REST API.

## Rejected alternatives

- **clientId, role or redirect patterns:** overlapping grants need precedence rules and make
  authorization a race for the first name.
- **All login flows in the first version:** user tokens reach beyond the team's own client (context
  2), and governing them needs settings Admin API v2 does not expose.
- **An allowlist for auth methods:** it protects only the team's own client. (The identity provider is
  not a team choice, see decision 5: it protects other clusters' workloads.)
- **Removing default-group membership from each service account:** works, but needs a group write
  through the classic API per client; refusing realms with role-carrying default groups keeps the
  operator read-only there.
- **Client CRs stay next to the Keycloak CR** (today): gives client authors admin power.
- **`<namespace>-<name>` or `<namespace>:<name>` as clientId:** see decision 4.

## Open questions for upstream

1. Is a cluster-wide watch limited to the operator's own OIDC client CRD acceptable, or should the
   client controller be a separate deployment, as raised in #45316?
2. Is a `_` in a clientId handled end to end by every Admin API v2 route and by the consoles? The
   server-side validation allows it; nothing else has been checked (UNVERIFIED).
3. Should delegation stay without the ServiceAccount annotation within one namespace, given that
   upstream requires the `operator.keycloak.org/kind` label even for same-namespace Secrets?
