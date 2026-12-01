# ADR 0002 – ServiceAccounts in other namespaces, bound by consent

Status: accepted; amended 2026-09-30 (Amendment 1)
Date: 2026-09-28
Supersedes: the namespace rules of ADR 0001 ("no namespace field", "subject from
`metadata.namespace`", "ServiceAccount must exist in the CR's namespace", review outcome 5).
The Admin API v2 fields and the secretless guards of ADR 0001 stay.

## Context

A `KeycloakOIDCClient` must live in the namespace of its `Keycloak` CR: the operator resolves
the immutable `spec.keycloakCRName` in the client CR's own namespace
(`operator/.../KeycloakClientBaseController.java:159-160` at upstream `6688a3d`, `:177-178` in the
fork; `KeycloakClientSpec.java:30-33`).
Client CRs therefore sit in an operator-admin namespace (`keycloak`) while workloads run
elsewhere (`orders`). ADR 0001 only allowed ServiceAccounts of the CR's own namespace, which
made the feature useless in that topology. PLAN §14 assumed the CR lives in the workload's
namespace; its goal still holds and is restated here: a CR author must not be able to bind a
workload of another namespace without that workload's consent.

Upstream precedent for consent by the referenced object: a Secret used by `secretRef` must carry
the label `operator.keycloak.org/kind` (`Constants.KEYCLOAK_KIND_ANNOTATION`) with the client kind as
value, otherwise it is treated as not found
(`KeycloakOIDCClientController.java:56-67`, commit `1232738075`).

## Decision

```yaml
apiVersion: k8s.keycloak.org/v2alpha1
kind: KeycloakOIDCClient
metadata:
  name: orders-api
  namespace: keycloak            # next to the Keycloak CR
spec:
  keycloakCRName: keycloak
  realm: platform
  client:
    loginFlows: [SERVICE_ACCOUNT]
    auth:
      method: federated-jwt
      identityProvider: kubernetes
      serviceAccountRef:
        namespace: orders          # optional, defaults to the CR's namespace
        name: orders-api
---
apiVersion: v1
kind: ServiceAccount
metadata:
  name: orders-api
  namespace: orders
  annotations:
    operator.keycloak.org/allowed-oidc-client: keycloak/orders-api
```

1. **Reference**: `auth.serviceAccountRef.{namespace,name}`; `namespace` defaults to the CR's
   namespace. The subject is derived as `system:serviceaccount:<namespace>:<name>`; `subject`
   stays hidden in the CRD and is always overwritten.
2. **Consent**: the ServiceAccount must carry the annotation
   `operator.keycloak.org/allowed-oidc-client` whose value, a comma-separated list, contains
   exactly `<client-cr-namespace>/<client-cr-name>`. Required for same-namespace references
   too, like the Secret label. A ServiceAccount with a deletion timestamp counts as absent.
3. **No UID in the consent value** (deviation from the Sol proposal, which suggested
   `<namespace>/<name>/<uid>`): the UID exists only after the CR is created, so a ServiceAccount
   manifest could not be written ahead of time (GitOps), and it adds no protection against the
   principal it targets: whoever can delete and recreate the CR under the same name can also
   edit it in place. Consent names the client CR, not one incarnation of it.
4. **Operator permissions**: `get` on `serviceaccounts` only, through a ClusterRole that the
   workload namespace binds with a RoleBinding to the operator's ServiceAccount. Binding it is
   the namespace owner's decision; without it the operator cannot read the ServiceAccount and
   fails closed with an RBAC error in the status. No `list`/`watch`: consent is re-checked on
   every reconciliation (poll interval, like Secrets today).
5. **Reconciliation**:

   | Event | Outcome |
   |---|---|
   | consent missing on first reconciliation | `HasErrors=True`, no Keycloak client created |
   | consent withdrawn, ServiceAccount deleted or namespace deleted | the managed client is **disabled** (`enabled=false`), `HasErrors=True`; disabled clients are excluded from the federated lookup |
   | RBAC missing (403) | `HasErrors=True` with an RBAC message, fail closed (disable as above) |
   | consent restored | desired representation applied, client enabled, `HasErrors=False` |
   | Keycloak unreachable | revocation pending, retried; revocation is eventual within the poll window |
   | transient Kubernetes API error (5xx, transport) while checking consent | client left unchanged (no request to Keycloak), `HasErrors=True` ("consent could not be checked"), retried |

   Only definitive signals disable a managed client: ServiceAccount absent, 403, annotation
   missing or not naming this client, deletion timestamp. Disabling on a transient API error
   would turn a control-plane hiccup into an application outage (decided after the fork-2
   review, which proposed failing closed on every read error).

   The base controller keeps the last applied client UUID and hash across error states, so it
   can tell a managed client that must be disabled from a reference that never resolved.

## Consequences

- Security goal: a CR author can bind a foreign workload only with (a) the namespace's
  RoleBinding for the operator and (b) the ServiceAccount's annotation naming this client CR.
  The duplicate-pair denial of service from ADR 0001 Context 5 requires the same consent.
- Residual: revocation is eventual (poll interval) and needs Keycloak to be reachable; a
  deleted and re-created ServiceAccount of the same name keeps the identity only if it carries
  the annotation again.
- RBAC scope: the operator gets no ServiceAccount access of its own. A first implementation
  put `@RBACRule(serviceaccounts, get)` on the controller; the generated controller ClusterRole
  is bound per namespace in the default build but cluster-wide under upstream's `cluster-wide`
  profile, which would void the RoleBinding layer. The rule was removed (fork-2 review);
  every namespace whose ServiceAccounts are referenced, the operator's own included, binds
  `keycloak-operator-serviceaccount-reader`.
- PoC changes: the `orders-api` client moves from the realm import to a `KeycloakOIDCClient` in
  `keycloak`; `deploy.sh` creates the ClusterRole binding in `orders` and the annotated
  ServiceAccount. New E2E cases: no consent (no client, token rejected), consent granted
  (token issued), consent withdrawn (client disabled, token rejected), consent restored,
  ServiceAccount re-created without annotation, RoleBinding removed.
- PLAN §14 is amended accordingly.

## Amendment 1 (2026-09-30): consent names the realm; enforcement follows the applied binding

Evidence: two review findings on the consent inputs and on the reconciliation state machine,
each confirmed by an adversarial verification.

1. **The consent value names the realm.** Decision 2 becomes: the annotation's comma-separated
   list must contain exactly `<client-cr-namespace>/<client-cr-name>@<realm>`, matched against
   the CR's `spec.realm`. An entry without `@<realm>` grants nothing, and the status says the value
   must name the realm. Reason: decision 3 makes consent writable ahead of time, so without the
   realm whoever creates the named CR first could point it at any realm and enrol the workload's
   identity there. `spec.realm` and `spec.keycloakCRName` are immutable, so the pinned value stays
   valid for the CR's lifetime.
   Residual: two `Keycloak` CRs in the same namespace with a realm of the same name are not told
   apart; creating client CRs in that namespace is already an operator-admin privilege.

   ```yaml
   annotations:
     operator.keycloak.org/allowed-oidc-client: keycloak/orders-api@platform
   ```

2. **Consent is enforced on the applied binding, not on the desired spec.** The status records
   the ServiceAccount a federated client was last applied with. Every reconciliation checks that
   binding's consent first, before the desired spec is validated or converted; a definitive refusal
   disables the managed client (row 2 of the table in decision 5) even when the desired spec is
   invalid or no longer federated, unless the same reconciliation successfully applies a
   configuration that no longer uses the refused binding (another consented ServiceAccount or a
   non-federated method); that migration replaces the binding instead of disabling. An invalid desired spec with consent intact leaves the applied
   client untouched and reports the error. The CRD rejects the invalid `auth` combinations
   (`federated-jwt` without `serviceAccountRef` or `identityProvider`, `serviceAccountRef` without
   `federated-jwt`, `secretRef` with `federated-jwt`); the controller keeps its own checks.

3. **The operator acts only on the client it applied.** Update and disable carry the applied
   UUID, and the server rejects a write whose UUID differs from the stored client's
   (`ServerManagedFieldValidation`), so a same-named replacement is never modified; the operator
   also reads the client first to report the ownership conflict clearly. Delete has no body, so it
   reads and compares the UUID and keeps a small race: a replacement created between the read and
   the delete is still deleted (closing it needs a conditional delete in Admin API v2).
   A federated CR never takes over an existing client: when no client was applied yet and one with
   the same clientId exists, nothing is written and the status reports the conflict. Other
   methods keep upstream's takeover, which migrations from realm imports rely on.

Residuals, beyond those in the Consequences above:

- While the `Keycloak` CR lacks the Admin API v2 feature, consent is still checked and reported,
  but a managed client cannot be disabled; a CR deleted in that state keeps its finalizer until the
  feature returns. A CR deleted after its `Keycloak` CR releases the finalizer, as upstream does, so
  a namespace can be deleted; its client may then remain on a server that outlives the CR.
- A client renamed directly in Keycloak escapes the operator: disable and delete look it up by
  clientId and find nothing. Renaming requires Keycloak admin rights.
- The status is the record of the applied binding. Whoever may write the `KeycloakOIDCClient`
  status subresource must be trusted like the operator.

A status that is wiped or lost cannot be fully recovered from the CR alone (Admin API v2 has no
client attribute to carry an ownership marker). The operator applies a desired spec only after
that spec's own consent check and never enables a client without current consent. On a definitive
consent refusal it disables a remote client that carries this CR's derived subject even without a
recorded status (the disable carries that client's uuid). A status from before this change (hash,
no uuid) adopts the uuid of the client under its clientId once, the semantics it was created
under.

## Amendment 2 (2026-09-30): the same-named-realm residual under delegation

Amendment 1 accepts that two `Keycloak` CRs in one namespace with a realm of the same name are not
told apart by the consent value, because creating client CRs in that namespace is an operator-admin
privilege. ADR 0003 proposes client CRs in application namespaces, which removes that privilege for
delegated clients. For them the guarantee moves to the grant: a delegated CR takes its Keycloak CR
and realm from the `KeycloakClientGrant` of its namespace and cannot name others (ADR 0003,
decision 2), and it needs no consent annotation, because it may bind only ServiceAccounts of its own
namespace (ADR 0003, decision 5). For client CRs in the Keycloak
namespace, Amendment 1 applies unchanged.
