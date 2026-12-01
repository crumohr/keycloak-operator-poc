# Keycloak Kubernetes Workload Identity PoC

[![e2e](https://github.com/crumohr/keycloak-operator-poc/actions/workflows/e2e.yml/badge.svg?branch=master)](https://github.com/crumohr/keycloak-operator-poc/actions/workflows/e2e.yml)

> **Status:** runs end to end locally and in GitHub Actions (`./mvnw clean verify`, KIND). The Keycloak fork is
> [`crumohr/keycloak`](https://github.com/crumohr/keycloak/tree/poc/kubernetes-workload-identity),
> branch `poc/kubernetes-workload-identity`, rebased onto upstream `main` of 1 December 2026. Decisions:
> [docs/adr/](docs/adr/), [docs/security-review.md](docs/security-review.md).

## Problem

A workload in Kubernetes that calls an OIDC-protected API usually authenticates to
Keycloak with a static client secret. That secret has to be created, distributed,
stored in a Kubernetes Secret and rotated, and whoever can read it can impersonate the
workload.

Kubernetes already gives every Pod a verifiable identity: a short-lived, audience-bound
ServiceAccount JWT, projected into the Pod and renewed by the kubelet. Keycloak can
accept such a JWT as a client assertion (Federated Client Authentication with a
Kubernetes identity provider). What is missing is the declarative link: the Keycloak
Operator's `KeycloakOIDCClient` resource cannot yet say "this client is the workload
running as ServiceAccount `orders-api`".

This PoC closes that gap and proves it end to end.

## Target developer experience

The developer declares the client once, next to the `Keycloak` CR, and the referenced
workload keeps only its projected ServiceAccount token (decided in
[docs/adr/0002](docs/adr/0002-cross-namespace-serviceaccount-consent.md)):

```yaml
# namespace keycloak (next to the Keycloak CR)
apiVersion: k8s.keycloak.org/v2alpha1
kind: KeycloakOIDCClient
metadata:
  name: orders-api
spec:
  keycloakCRName: keycloak
  realm: platform
  client:
    loginFlows: [SERVICE_ACCOUNT]
    auth:
      method: federated-jwt
      identityProvider: kubernetes
      serviceAccountRef:
        namespace: orders          # defaults to the CR's namespace
        name: orders-api
---
# namespace orders: the workload's namespace grants the binding
apiVersion: v1
kind: ServiceAccount
metadata:
  name: orders-api
  annotations:
    operator.keycloak.org/allowed-oidc-client: keycloak/orders-api@platform
---
# namespace orders: lets the operator read ServiceAccounts here (its ClusterRole has
# only "get" on ServiceAccounts; binding it is the namespace owner's decision)
kind: RoleBinding
roleRef:
  kind: ClusterRole
  name: keycloak-operator-serviceaccount-reader
```

The reference resolves to the subject `system:serviceaccount:orders:orders-api`, but
only with the workload's consent: the ServiceAccount's annotation must name the client
CR and its realm (`<namespace>/<name>@<realm>`, [ADR 0002, Amendment
1](docs/adr/0002-cross-namespace-serviceaccount-consent.md)), and its namespace must
bind the operator's ServiceAccount-reader ClusterRole. Without consent no Keycloak client
is created; when consent is withdrawn, the managed client is disabled. The operator
re-checks the applied binding's consent on every reconciliation of the client (the poll
interval, short in this PoC's deployment).

## Architecture

```text
┌──────────── Namespace: keycloak ──────────────┐   ┌──────── Namespace: orders ────────┐
│                                               │   │                                   │
│  KeycloakOIDCClient/orders-api                │   │  ServiceAccount/orders-api        │
│    auth.method: federated-jwt                 │   │    annotation: allowed-oidc-client│
│    auth.serviceAccountRef: orders/orders-api ─┼──►│     = keycloak/orders-api@platform│
│            │                                  │   │  RoleBinding: operator may "get"  │
│            ▼ reconcile (checks consent)       │   │    ServiceAccounts here           │
│  Keycloak Operator ──── Admin API v2 ───┐     │   │            │                      │
│                                         ▼     │   │            │ projected JWT        │
│  Keycloak                                     │   │            ▼ (aud = realm issuer) │
│    client orders-api                          │   │  Deployment orders-api (Quarkus)  │
│      federated-jwt                            │◄──┼── client_credentials with the JWT │
│      identity provider: kubernetes            │   │    as client assertion            │
│      subject: system:serviceaccount:          │   │            ▲                      │
│               orders:orders-api               │───┼── access token                    │
│    identity provider "kubernetes":            │   │                                   │
│      issuer + JWKS of the cluster             │   └───────────────────────────────────┘
└───────────────────────────────────────────────┘
```

No static OIDC client secret participates in the workload's authentication. Keycloak
verifies the projected token against the cluster's JWKS, checks issuer, audience and
expiry, and finds the client by the token's subject.

## Repository layout

| Path | Content |
|---|---|
| `keycloak/` | Git submodule: Keycloak fork, pinned commit, branch `poc/kubernetes-workload-identity` |
| `keycloak-build/` | Maven module that builds the patched Keycloak server and Operator and their images |
| `demo-app/` | Minimal Quarkus application that authenticates with its projected ServiceAccount token |
| `deployment/` | KIND configuration and Kubernetes manifests |
| `integration-tests/` | KIND lifecycle and end-to-end security tests |
| `docs/` | Architecture decisions and the security review |

## Prerequisites

- JDK 25 (the Keycloak reactor is built with it, as in upstream CI; our modules target 21)
- Docker with about 8 GB of memory for the KIND cluster (Keycloak, PostgreSQL, the
  operator and the demo); the first build also needs a few GB of disk for images
- Network access to Maven Central, npm (Keycloak's admin console build) and container
  registries on the first build
- `kind` and `kubectl` are downloaded, checksum-verified, by the build

## Usage

```bash
git clone --recurse-submodules https://github.com/crumohr/keycloak-operator-poc.git
cd keycloak-operator-poc
./mvnw clean verify                             # full PoC; the KIND cluster is removed afterwards
./mvnw -Pdev clean verify                       # keep the KIND cluster for kubectl inspection
./mvnw -Pskip-keycloak verify                   # reuse the previously built Keycloak and Operator images
./mvnw -Pskip-keycloak -Pextended verify        # additionally run the token-renewal test (about eight minutes longer)
./mvnw -pl keycloak-build -Pfork-tests verify   # the Keycloak fork's own tests (no cluster, no Docker)
```

The `-Pfork-tests` profile (declared in `keycloak-build/pom.xml`) runs the tests the nested
Keycloak reactor build skips: the operator's unit tests (everything under `operator/src/test`
except the `testsuite/integration` classes, which need a real cluster) and the Admin v2 tests
the fork's commits touch, started the same way upstream runs them (the Keycloak test framework
against a locally started Keycloak distribution). It builds the required Keycloak modules first
and needs neither Docker nor a cluster; CI runs the same command in its own job.

Any verify run accepts `-Dkind.kubelet.verbosity=<n>`, unset by default: it sets the kubelet log
verbosity of the KIND node. Verbosity 4 makes the kubelet log every projected-volume remount and
every failed token request, which is the evidence a stalled token rotation leaves behind.

Maven downloads the pinned `kind` and `kubectl` binaries itself; Docker and a JDK are the
only other prerequisites. The build creates the KIND cluster, deploys the operator,
Keycloak, the realm, the demo workload and the `KeycloakOIDCClient` CR that creates the
PoC client (the deployment shortens the operator's client poll interval so consent
changes converge within seconds instead of the 60 s default), then runs the E2E tests.
The tests reach Keycloak and the demo on `http://127.0.0.1:30080` and
`http://127.0.0.1:30081` (NodePorts mapped to the host by KIND) with the kubeconfig the
build wrote to `integration-tests/target/kind/kubeconfig`; a failed run leaves its
diagnostics in `integration-tests/target/diagnostics/`.

The full non-skip `./mvnw clean verify` builds the Keycloak reactor through the `keycloak/`
submodule first. `-Pskip-keycloak` reuses the images already in the local Docker daemon and
the operator manifests from the previously built Keycloak tree, which is the fast path while
iterating on the manifests and tests.

## Quarkus configuration of the workload

```properties
quarkus.oidc-client.auth-server-url=${KEYCLOAK_REALM_URL}
quarkus.oidc-client.client-id=${OIDC_CLIENT_ID:orders-api}
quarkus.oidc-client.grant.type=client
quarkus.oidc-client.credentials.jwt.source=bearer
quarkus.oidc-client.credentials.jwt.token-path=${TOKEN_PATH:/var/run/secrets/keycloak/token}
```

There is no `quarkus.oidc-client.credentials.secret`. Quarkus reads the projected token
file, caches it until its `exp` and re-reads it at 85 % of its lifetime; the kubelet
rotates it at 80 %, so a rotation is picked up without a restart. The Deployment mounts the
token with `audience` set to the realm issuer URL and `expirationSeconds: 600`, and
disables the default ServiceAccount token mount (`automountServiceAccountToken: false`).

## Security properties under test

The failsafe E2E tests in `integration-tests/src/test/java` run against the deployed cluster
and prove the invariant end to end:

1. **Valid ServiceAccount**: the demo obtains an access token whose `azp` is `orders-api` and
   whose `iss` is the PoC realm, calls `/api/orders` with it, and a TokenRequest token for
   `orders:orders-api` posted directly to the token endpoint also succeeds.
2. **Wrong ServiceAccount**: a token for another ServiceAccount of the same namespace is
   rejected with HTTP 401 `error=invalid_client`, both with and without a `client_id`
   parameter.
3. **No static client secret**: the demo Deployment references no Secret of any kind, the
   `orders` namespace contains no Secret carrying client credentials, the Keycloak client's
   `clientAuthenticatorType` is `federated-jwt` and its subject is
   `system:serviceaccount:orders:orders-api` (checked through the Admin REST API using the
   operator's initial admin Secret, which only the test harness reads), and a
   `client_credentials` grant with a static secret is rejected. The client is created by
   the operator from the `KeycloakOIDCClient` CR through Admin API v2, so it carries no
   secret at all (if Keycloak ever generates one anyway, the test proves that very secret
   worthless).
4. **Token renewal** (tagged `extended`, run with `-Pextended`): the kubelet rotates the
   projected token at 80% of its 600 s lifetime; the demo keeps obtaining access tokens from
   the rotated file, with a later `iat`, and the Pod's `restartCount` is unchanged.
5. **Namespace isolation**: a ServiceAccount named `orders-api` in namespace `attacker` has
   the subject `system:serviceaccount:attacker:orders-api` and is rejected with
   `invalid_client`.
6. **Consent** (`ConsentIT`, each case with its own ServiceAccount and client CR): a client
   CR pointing at a ServiceAccount without the consent annotation reports an error, creates
   no Keycloak client and the token is rejected with `invalid_client`; granting consent
   creates the enabled client bound to `system:serviceaccount:orders:<name>`; withdrawing
   consent disables the managed client and the token is rejected; consent can be restored
   the same way; a deleted and re-created ServiceAccount stays disabled until it consents
   again; an annotation naming another client CR grants nothing; and a namespace without
   the RoleBinding for the operator fails closed with an RBAC error and no client. The
   consent value pins the realm (ADR 0002, Amendment 1): an entry naming the client CR
   but another realm, and one without `@<realm>`, create no client, reject the token, and
   the status says the value must name the client as `<namespace>/<name>@<realm>`.
   Enforcement follows the applied binding, not the desired spec: after the client was
   applied, a CR update the server rejects followed by a withdrawn consent still disables
   the client; a migration to another consented ServiceAccount keeps the client enabled
   under the new subject, records `status.appliedServiceAccount`, and a later withdrawal
   of the old ServiceAccount's consent changes nothing, while the old ServiceAccount's
   token is already rejected. The CRD refuses the invalid `auth` combinations at admission
   (HTTP 422 with the rule's message), so an invalid CR never reaches Keycloak; and a
   federated CR never takes over an existing Keycloak client of the same name: the status
   reports the ownership conflict and the pre-existing client is left untouched. Every
   rejection runs after a positive control (a matching subject is accepted in the same test
   run).

## Known limitations

From the adversarial review in [docs/security-review.md](docs/security-review.md):

- Anyone who can create Pods in a namespace can run them as any ServiceAccount there,
  including a consented one. The namespace is the trust boundary, as for any Kubernetes
  workload identity.
- A projected token is reusable until its `exp` (upstream `KubernetesIdentityProvider`
  design); it outlives a deleted and re-created ServiceAccount within that window. Keep
  `expirationSeconds` short.
- Revocation is eventual: consent is re-checked on the operator's poll interval (5 s in this
  PoC's deployment, 60 s by default) and needs Keycloak to be reachable. Transient Kubernetes
  API errors leave the client unchanged.
- The operator does not repair changes made directly in Keycloak, or a client deleted there,
  while the CR is unchanged (upstream behaviour; a withdrawn-consent client is re-disabled on
  every poll).
- Two enabled clients with the same identity provider and subject deny service to each
  other; a server-side uniqueness check is a follow-up.
- Under upstream's `cluster-wide` operator build, the operator's `view` binding would
  presumably grant ServiceAccount reads everywhere, leaving the annotation as the only
  consent (not built here).
- The operator itself still authenticates to Keycloak with a static admin service client
  secret (`keycloak-admin`), which is upstream's design and outside the workload path.
- A client created through Admin API v2 must set `enabled: true` explicitly.
- `/demo/*` endpoints are unauthenticated diagnostics for the tests; never deploy the demo as
  is.
- `-Pexternal-cluster` skips KIND but is not wired for the tests.
- The token-renewal test (`-Pextended`) failed once in four local runs: the kubelet did not
  rotate the projected token within 18 minutes although the Pod and the kubelet were healthy,
  so the demo ran into its expired token. In the passing runs the kubelet rotated after
  480–540 s. Unresolved; the nightly `renewal.yml` runs it with kubelet verbosity 4 to catch a recurrence.

## Relationship to upstream Keycloak

The `keycloak/` submodule pins `keycloak/keycloak` `main` (`c49922556b`, 1 December 2026)
plus four commits on `poc/kubernetes-workload-identity`, written to be proposed upstream:

1. **Admin v2: persist client policy changes to created and updated clients** – client
   policy executors with auto-configure now take effect through Admin API v2, which
   stored the client from the v2 payload and lost their changes; only the fields an
   executor changed are applied, and v2's default of full scope off is unchanged.
   An upstream bug fix independent of the other three commits (related to
   [keycloak#47576](https://github.com/keycloak/keycloak/issues/47576), which is about evaluation input only).
2. **Admin v2: support federated client authentication** – `identityProvider` and `subject`
   on `OIDCClientRepresentation.Auth`, mapped to the `jwt.credential.*` attributes the
   `federated-jwt` authenticator reads, validation, no secret exposed for federated clients,
   tests ([ADR 0001](docs/adr/0001-federated-client-auth-api.md)).
3. **Operator: act only on the Keycloak client a CR applied** – the applied client's uuid
   kept in the status across polls, error states and while the Client Admin API v2 feature
   is off; update and delete verify the uuid before acting, so a client re-created under
   the same `clientId` is neither modified nor deleted; the finalizer is kept while the
   client cannot be deleted. Useful for every client CR on its own, independent of the
   other three commits ([ADR 0002 Amendment 1](docs/adr/0002-cross-namespace-serviceaccount-consent.md)).
4. **Operator: support ServiceAccount references for federated client authentication** –
   `auth.serviceAccountRef` on `KeycloakOIDCClient`, the realm-pinned consent annotation,
   the bindable ServiceAccount-reader ClusterRole, disable on withdrawn consent, tests and
   the operator guide ([ADR 0002](docs/adr/0002-cross-namespace-serviceaccount-consent.md)).
   Builds on the second and third commits.

The server-side federated client authentication with a Kubernetes identity provider is
already upstream. Before a pull request: an upstream issue to reference (`Closes #…`),
`Signed-off-by` on each commit, and the note on AI assistance that Keycloak's
`CONTRIBUTING.md` requires. Everything specific to this PoC (KIND, the demo, the tests)
stays in this repository.

## How this PoC was built

With AI coding agents for research, implementation and review; the decisions, the
verification of every review finding and the end-to-end tests are the author's
responsibility.

## CI status

[`.github/workflows/e2e.yml`](.github/workflows/e2e.yml) runs the same `./mvnw --batch-mode
clean verify` on Temurin 25, plus a `fork-tests` job that runs
`./mvnw --batch-mode -pl keycloak-build -Pfork-tests verify` for the fork's own tests; both
upload the diagnostics on failure.
[`.github/workflows/renewal.yml`](.github/workflows/renewal.yml) runs nightly at 02:17 UTC (and
on demand): the full build with `-Pextended` and `-Dkind.kubelet.verbosity=4`, with the
diagnostics of every run – passing or not – kept as an artifact for 14 days, because the
baseline of a healthy rotation is what a future failure is compared against. Both jobs of
`e2e.yml` are green since 1 December 2026; `renewal.yml` runs from its first scheduled night on.
