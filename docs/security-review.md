# Security review (Phase 6)

Two independent adversarial reviews on 2026-09-28 (AI-assisted), blind to the implementers'
reasoning. Every finding was verified in the code before deciding.

## Fixed

| Finding | Severity | Verified at | Fix |
|---|---|---|---|
| Consent revocation fails open: an unchanged poll writes `uuid: null` into the status, and any non-ServiceAccount error dropped UUID and hash, so a later withdrawal never disabled the client | high | `KeycloakClientBaseController`: `build()` used only a freshly set UUID; `updateErrorStatus` retained UUID/hash only for ServiceAccount errors | status keeps the last applied UUID unless a new apply replaces it; every error keeps the last applied hash; tests for apply → unchanged poll → withdrawal and apply → unrelated error → withdrawal |
| Deleting a CR deletes the same-named Keycloak client even if this CR never applied it; with consent a CR author could remove a client they could not otherwise touch | critical | `cleanup()` called `deleteClient()` unconditionally | delete only when the status carries a UUID; tests for both cases |
| The deployed PoC created the client through a realm import, so no E2E test exercised consent | critical | `deployment/kubernetes/templates/02-realm-import.yaml` | client moved to a `KeycloakOIDCClient`, annotated ServiceAccount and RoleBinding; consent E2E cases (`ConsentIT`) |
| An earlier revision granted the operator `get serviceaccounts` through a controller role that becomes cluster-wide under the `cluster-wide` build | medium | generated manifests | `@RBACRule` removed; only the bindable reader ClusterRole mentions ServiceAccounts |

## Accepted as known limitations (documented in the README)

| Finding | Severity | Why it stays |
|---|---|---|
| Anyone who can create Pods in a namespace can run them as any ServiceAccount there, including a consented one | high | inherent to Kubernetes workload identity; the namespace is the trust boundary |
| A projected token is reusable until `exp` and survives ServiceAccount deletion/re-creation within that window (no TokenReview, no UID in the subject) | medium | upstream `KubernetesIdentityProvider` design (`reusePermitted = true`); keep `expirationSeconds` short |
| Drift: changes made directly in Keycloak, or a deleted client, are not repaired while the CR is unchanged (a withdrawn-consent client is re-disabled on every poll) | medium | upstream operator behaviour; realm administrators are trusted |
| Duplicate `(identityProvider, subject)` pairs deny service or, after a disable, let the other client capture the pair | medium | needs realm-admin rights or the ServiceAccount's consent; a server-side uniqueness check is a follow-up (ADR 0001 review outcome 6) |
| Under the `cluster-wide` build, the operator's upstream `view` RoleBinding would presumably become cluster-wide and include ServiceAccounts, leaving the annotation as the only consent | medium | upstream binding, not built here (UNVERIFIED); ADR 0002 residual |
| Multiple Kubernetes identity providers in one realm: the subject carries no cluster, so a CR could bind cluster B's IdP while consent was given in cluster A | low | the PoC has one IdP; document that one realm should trust one cluster per IdP alias |
| `/demo/call` is unauthenticated and returns the protected `/api/orders` response | low | demo-only diagnostic endpoint for the E2E tests; never deploy the demo as is |
