# ADR 0001 – Federated client authentication in Admin API v2 and the `KeycloakOIDCClient` CRD

- **Status:** accepted with the changes from the review (see "Review outcome")
- **Date:** 2026-09-28
- **Base:** `keycloak/keycloak` `main` at `6688a3d` (rebased onto `c49922556b`, 1 December 2026)
- **Evidence:** two independent code research passes over the Keycloak tree; no disagreement on facts

## Context

Established by research (paths relative to the Keycloak root):

1. **The server side already works.** `federated-jwt` (`FederatedJWTClientAuthenticator`) with an
   identity provider of type `kubernetes` authenticates a `client_credentials` request whose
   `client_assertion` is a projected ServiceAccount token. Features `client-auth-federated` and
   `kubernetes-service-accounts` are `DEFAULT` (`common/.../Profile.java:111,116`). An in-tree
   operator test, `KeycloakKubernetesJwtTest`, exercises it in a real cluster.
2. **Client configuration** is `clientAuthenticatorType=federated-jwt` plus two client
   attributes: `jwt.credential.issuer` = the identity provider **alias**, `jwt.credential.sub` =
   the expected `sub` (`FederatedJWTClientAuthenticator.java:34-35`, labels "Identity provider"
   and "Federated subject").
3. **Admin API v2 cannot express it.** `OIDCClientRepresentation.Auth` has `method`, `secret`,
   `certificate`; `method: federated-jwt` is accepted, but there is no field for the two
   attributes, unknown fields are rejected (`ClientResourceTypeProvider.validateUnknownFields`),
   and `OIDCClientModelSchema.getAuth/setAuth` maps only `method` and `secret`. Classification:
   **B, small model extension.**
4. **The operator reconciles through Admin API v2 only.** `KeycloakOIDCClientRepresentation`
   extends `OIDCClientRepresentation`; its `auth` is swapped to `AuthWithSecretRef extends Auth`
   (`@SchemaSwap`), which hides `secret` and adds `secretRef`, resolved in
   `KeycloakOIDCClientController.prepareRepresentation` in the CR's own namespace. New `Auth`
   fields appear in the CRD automatically.
5. **The client is looked up by the assertion, not by `client_id`.**
   `DefaultClientAssertionStrategy.lookup` resolves the IdP from `iss`, then the client from the
   attributes `{jwt.credential.issuer: <alias>, jwt.credential.sub: <sub>}`
   (`DefaultAlternativeLookupProvider.java:85-90`). **If two enabled clients carry the same pair,
   the lookup returns no client and authentication fails for both.**

Consequence of 5: whoever can create a client with a given `(identityProvider, subject)` pair can
deny service to the legitimate client with that pair. Through the CRD, a free-form `subject` would
let a user in namespace `attacker` target `system:serviceaccount:orders:orders-api`.

## Decision

### Keycloak Admin API v2 (generic, no Kubernetes coupling)

Add two fields to `OIDCClientRepresentation.Auth`, named after the authenticator's own labels:

| Field | Maps to | Meaning |
|---|---|---|
| `identityProvider` | attribute `jwt.credential.issuer` | alias of the realm identity provider that issues the client assertion |
| `subject` | attribute `jwt.credential.sub` | expected `sub` of the client assertion |

- Mapped both ways in `OIDCClientModelSchema.getAuth/setAuth`.
- Conditional validation mirroring `ClientSecretNotBlank`: both required when
  `method == federated-jwt`; rejected when another method is set.
- `equals`/`hashCode`, OpenAPI descriptions, mapper, validation and API tests updated;
  `ClientRepresentationComparator`/`InteropTest` parity kept.

Flat fields follow the existing style of `Auth` (`secret`, `certificate`). Rejected: a nested
`federated: {...}` object (inconsistent with the flat siblings) and Kubernetes-specific fields
in Keycloak (the server model stays IdP-agnostic).

### Operator CRD (Kubernetes convenience, namespace-bound)

```yaml
apiVersion: k8s.keycloak.org/v2alpha1
kind: KeycloakOIDCClient
metadata:
  name: orders-api
  namespace: orders
spec:
  keycloakCRName: keycloak
  realm: platform
  client:
    loginFlows:
      - SERVICE_ACCOUNT
    auth:
      method: federated-jwt
      identityProvider: kubernetes
      serviceAccountRef:
        name: orders-api
```

- `AuthWithSecretRef` gains `serviceAccountRef` with a single field `name`. There is no
  `namespace` field: a cross-namespace reference is not expressible. (Superseded by ADR 0002:
  `serviceAccountRef.namespace` exists, bound by the ServiceAccount's consent.)
- `subject` is **hidden** from the CRD schema, like `secret`. The controller sets it to
  `system:serviceaccount:<metadata.namespace>:<serviceAccountRef.name>`. A user of the CRD can
  therefore only produce subjects of their own namespace, which removes the duplicate-pair attack
  across namespaces (Context 5).
- `serviceAccountRef` requires `method: federated-jwt`; any other method with a
  `serviceAccountRef`, or `federated-jwt` without one, is a reconciliation error in the status.
- The referenced ServiceAccount must exist in the CR's namespace; a missing one is handled like
  a missing `secretRef` Secret (error condition, retried on the poll interval). The operator gets
  RBAC `get` on `serviceaccounts`; it never reads Secrets for this path.
- `identityProvider` stays user-settable: identity providers are realm configuration owned by
  realm administrators, not by CR authors.

The original plan's candidate `method: federated` is replaced by the existing provider id
`federated-jwt`, because `Auth.method` takes provider ids everywhere else.

### Out of the CRD

The Kubernetes identity provider itself (alias, issuer, JWKS discovery) is realm configuration.
The PoC creates it with the realm (import), which also guarantees the `federated-jwt` execution
in the `clients` flow (`DefaultAuthenticationFlows.java:522` adds it only at realm
creation).

## Consequences

- Fork commits, as delivered: (0) `c14997ebca` Admin v2: persist client policy changes to created
  and updated clients (an upstream bug found while designing ADR 0004), (1) `7b33e570ed` Admin v2:
  federated client authentication fields, (2) `b8b92dd1c9` Operator: act only on the Keycloak client
  a CR applied (ownership, ADR 0002 Amendment 1), (3) `25b9b77700` Operator: ServiceAccount
  references with consent (ADR 0002); the operator guide changes travel with commits 2 and 3. The planned "expose federated auth in the
  CRD" commit disappeared: inheritance does it.
- Residual risks for Phase 6:
  - two CRs in the **same** namespace referencing the same ServiceAccount collide (both fail);
  - a client created through Admin API v1/v2 directly can still collide with any pair;
    a uniqueness check on `(identityProvider, subject)` at write time would close this in
    Keycloak itself and is a candidate follow-up;
  - whether a `client_id` form parameter that differs from the resolved client is rejected;
  - a deleted and re-created ServiceAccount of the same name keeps the identity (the subject has
    no UID).

## Open for review

1. Field names `identityProvider` / `subject` versus `federatedSubject` or a nested object.
2. Hiding `subject` in the CRD versus allowing it for non-Kubernetes identity providers.
3. Missing ServiceAccount: blocking error (as decided) versus warning-and-apply.
4. Whether the uniqueness check belongs in this change set.

## Review outcome (2026-09-28)

Verdict: accept with changes. Adopted:

1. **Context 5, corrected**: an uncached lookup that finds two enabled clients fails
   authentication for both; a cached, still-matching client (cache expires 60 minutes after
   last access, `DefaultAlternativeLookupProviderFactory.java:25-33`) is returned before the
   duplicate search. A later validation compares a present `client_id` form parameter with the
   resolved client and fails on mismatch (`AbstractJWTClientValidator.java:109-127`, tested in
   `KubernetesClientAuthTest.java:89-99`).
2. **No secret on the federated path (High)**: `secretRef` and `secret` are rejected with
   `federated-jwt`, in the operator before any Secret lookup and in Admin API v2 validation.
3. **Method switches (High)**: `OIDCClientModelSchema.setAuth` removes both `jwt.credential.*`
   attributes whenever `auth` is absent or the method is not `federated-jwt`, and replaces both
   on federated updates, so no stale lookup identity survives a switch.
4. **Runtime extraction**: `serviceAccountRef` is read from the runtime representation's
   additional fields and removed from the outgoing payload (as `secretRef` is); the outgoing
   `subject` is always overwritten with the derived value; a CRD structure test asserts that
   `auth` exposes neither `subject` nor `secret`.
5. **Update semantics**: a changed `serviceAccountRef` pointing to a missing ServiceAccount is a
   blocking error; the previously applied server configuration stays until the reference
   resolves. Documented and tested together with method switch and CR deletion.
6. **No uniqueness check in this change set**: duplicates of `(identityProvider, subject)` are a
   server-wide lookup property; a follow-up, not part of this PoC's fork commits. The
   same-namespace collision is documented.
7. `spec.client.clientId` is dropped from the example: the operator sets the client id from
   `metadata.name`.
