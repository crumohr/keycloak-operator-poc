/*
 * Test 6: consent for a cross-namespace ServiceAccount reference (ADR 0002). A
 * KeycloakOIDCClient CR in the operator namespace may bind a ServiceAccount of a
 * workload namespace only for as long as that ServiceAccount consents (the annotation
 * names the exact client CR and its realm) and the namespace lets the operator read it
 * (the RoleBinding). The cases walk one ServiceAccount/client pair, consent-a, through its
 * lifecycle and use dedicated pairs for the standalone cases, so the orders-api
 * workload of tests 1-5 is never disturbed; the class cleans up after itself.
 *
 * Amendment 1 adds its rules as cases of their own: the consent value pins the
 * realm, enforcement follows the applied binding rather than the desired spec,
 * the CRD refuses the invalid auth combinations before anything reaches Keycloak,
 * and a federated first apply never takes over an existing client of the same name.
 *
 * Every case that asserts a rejection first runs the positive control
 * (assertMatchingSubjectIsAccepted), so a rejected token proves the missing consent,
 * not a broken harness. All waits poll with a timeout and name what they wait for.
 */
package de.taures.poc.keycloak.it;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import com.fasterxml.jackson.databind.JsonNode;

import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.SecretKeySelector;
import io.fabric8.kubernetes.api.model.ServiceAccount;
import io.fabric8.kubernetes.api.model.ServiceAccountBuilder;
import io.fabric8.kubernetes.client.KubernetesClientException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ConsentIT {

    private static final String CONSENT_ANNOTATION = "operator.keycloak.org/allowed-oidc-client";

    /** The lifecycle pair of the first five cases. */
    private static final String CLIENT_A = "consent-a";
    /** Standalone case: the annotation names another client CR. */
    private static final String CLIENT_B = "consent-b";
    /** Standalone case: a namespace without the RoleBinding for the operator. */
    private static final String NORBAC_CLIENT = "consent-norbac";
    private static final String NORBAC_NAMESPACE = "consent-norbac";
    /** Standalone case: the consent names the client CR but another realm. */
    private static final String OTHER_REALM_CLIENT = "consent-other-realm";
    /** Standalone case: the consent value carries no realm. */
    private static final String NO_REALM_CLIENT = "consent-no-realm";
    /** Standalone case: a server-rejected desired spec does not stop the consent enforcement. */
    private static final String INVALID_SPEC_CLIENT = "consent-invalid-spec";
    /** Migration case: the CR moves from one consented ServiceAccount to another. */
    private static final String MIGRATION_CLIENT = "consent-migrate";
    private static final String MIGRATION_FROM_SA = "consent-migrate-a";
    private static final String MIGRATION_TO_SA = "consent-migrate-b";
    /** CRD admission cases: the API server refuses the two invalid CRs, so they never exist. */
    private static final String CRD_SECRET_REF_CLIENT = "consent-crd-secret-ref";
    private static final String CRD_NO_REF_CLIENT = "consent-crd-no-ref";
    private static final String CRD_VALID_CLIENT = "consent-crd-valid";
    /** Standalone case: a federated CR must not take over an existing client of the same name. */
    private static final String TAKEOVER_CLIENT = "consent-takeover";

    /**
     * Generous against the deployment's poll interval (5 s) and the operator's error
     * retry (10 s): a consent change must converge within, not at, the timeout.
     */
    private static final Duration RECONCILE_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration RECONCILE_POLL = Duration.ofSeconds(2);
    /** Covers several polls and error retries: the withdrawal of a non-applied binding must
     * change nothing while the operator keeps reconciling. */
    private static final Duration STABILITY_WINDOW = Duration.ofSeconds(30);

    @AfterAll
    static void cleanup() {
        // Idempotent: whatever the cases created is gone when the class ends, including
        // the Keycloak clients, whose deletion the operator performs while removing the
        // CRs' finalizers. The CRD admission cases created no CRs. The takeover case's
        // directly created client is removed after its CR, so the operator cannot adopt
        // the name in between.
        for (String client : List.of(CLIENT_A, CLIENT_B, NORBAC_CLIENT, OTHER_REALM_CLIENT,
                NO_REALM_CLIENT, INVALID_SPEC_CLIENT, MIGRATION_CLIENT, CRD_VALID_CLIENT,
                TAKEOVER_CLIENT)) {
            deleteOidcClient(client);
        }
        deleteClientDirectly(TAKEOVER_CLIENT);
        for (String serviceAccount : List.of(CLIENT_A, CLIENT_B, OTHER_REALM_CLIENT, NO_REALM_CLIENT,
                INVALID_SPEC_CLIENT, MIGRATION_FROM_SA, MIGRATION_TO_SA, CRD_SECRET_REF_CLIENT,
                CRD_NO_REF_CLIENT, CRD_VALID_CLIENT, TAKEOVER_CLIENT)) {
            TestSupport.k8s().serviceAccounts().inNamespace(TestSupport.ORDERS_NAMESPACE)
                    .withName(serviceAccount).delete();
        }
        TestSupport.k8s().namespaces().withName(NORBAC_NAMESPACE).delete();
    }

    // --- case 1: no consent --------------------------------------------------

    @Test
    @Order(1)
    void withoutConsentNoClientIsCreatedAndTheTokenIsRejected() {
        createServiceAccount(CLIENT_A, null);
        createOidcClient(CLIENT_A);

        KeycloakOidcClientCr.Condition errors = awaitCondition(CLIENT_A, true, "does not consent");

        assertNull(TestSupport.findClient(CLIENT_A),
                "without consent no Keycloak client with that name may exist (the CR reports: " + errors.getMessage() + ")");

        assertServiceAccountIsRejected(CLIENT_A);
    }

    // --- case 2: consent granted --------------------------------------------

    @Test
    @Order(2)
    void grantedConsentCreatesAnEnabledClientBoundToThatSubject() {
        setConsent(CLIENT_A, clientCr(CLIENT_A));

        awaitCondition(CLIENT_A, false, null);

        JsonNode client = TestSupport.findClient(CLIENT_A);
        assertNotNull(client, "with consent the Keycloak client must exist");
        assertTrue(client.path("enabled").asBoolean(false), "the client must be enabled");
        assertEquals("federated-jwt", client.path("clientAuthenticatorType").asText(),
                "the operator must create the client with federated-jwt authentication");
        assertEquals("system:serviceaccount:" + TestSupport.ORDERS_NAMESPACE + ":" + CLIENT_A,
                client.path("attributes").path("jwt.credential.sub").asText(),
                "the client must be bound to the referenced ServiceAccount's subject");

        TestSupport.Response grant = TestSupport.clientCredentialsGrant(
                TestSupport.serviceAccountToken(TestSupport.ORDERS_NAMESPACE, CLIENT_A), null);
        assertTrue(grant.isOk(),
                "the referenced ServiceAccount's token must be accepted after consent was granted (status " + grant.status() + ")");
    }

    // --- case 3: consent withdrawn -------------------------------------------

    @Test
    @Order(3)
    void withdrawnConsentDisablesTheClientAndRejectsTheToken() {
        setConsent(CLIENT_A, null);

        awaitCondition(CLIENT_A, true, "does not consent");

        JsonNode client = TestSupport.findClient(CLIENT_A);
        assertNotNull(client, "the client stays managed after consent was withdrawn");
        assertFalse(client.path("enabled").asBoolean(true), "the managed client must be disabled");

        assertServiceAccountIsRejected(CLIENT_A);
    }

    // --- case 4: consent restored --------------------------------------------

    @Test
    @Order(4)
    void restoredConsentReEnablesTheClient() {
        setConsent(CLIENT_A, clientCr(CLIENT_A));

        awaitCondition(CLIENT_A, false, null);

        JsonNode client = TestSupport.findClient(CLIENT_A);
        assertNotNull(client, "the client must still exist");
        assertTrue(client.path("enabled").asBoolean(false), "the client must be enabled again");

        TestSupport.Response grant = TestSupport.clientCredentialsGrant(
                TestSupport.serviceAccountToken(TestSupport.ORDERS_NAMESPACE, CLIENT_A), null);
        assertTrue(grant.isOk(),
                "the ServiceAccount's token must be accepted again after consent was restored (status " + grant.status() + ")");
    }

    // --- case 5: ServiceAccount re-created without the annotation -------------

    @Test
    @Order(5)
    void recreatedServiceAccountWithoutConsentStaysDisabled() {
        TestSupport.k8s().serviceAccounts().inNamespace(TestSupport.ORDERS_NAMESPACE).withName(CLIENT_A).delete();
        createServiceAccount(CLIENT_A, null);

        awaitCondition(CLIENT_A, true, null);

        JsonNode client = TestSupport.findClient(CLIENT_A);
        assertNotNull(client, "the client stays managed");
        assertFalse(client.path("enabled").asBoolean(true),
                "a re-created ServiceAccount keeps the identity only if it consents again: the client stays disabled");

        assertServiceAccountIsRejected(CLIENT_A);
    }

    // --- case 6: consent naming another client CR -----------------------------

    @Test
    @Order(6)
    void consentNamingAnotherClientGrantsNothing() {
        createServiceAccount(CLIENT_B, clientCr("some-other-client"));
        createOidcClient(CLIENT_B);

        awaitCondition(CLIENT_B, true, "does not consent");

        JsonNode client = TestSupport.findClient(CLIENT_B);
        if (client != null) {
            // Never observed with this operator (the first reconciliation fails, so the
            // client is never created); if it ever is, it must not be usable.
            assertFalse(client.path("enabled").asBoolean(true),
                    "a client named in nobody's consent must not be enabled");
        }

        assertServiceAccountIsRejected(CLIENT_B);
    }

    // --- case 7: namespace without the RoleBinding ----------------------------

    @Test
    @Order(7)
    void withoutRoleBindingTheOperatorFailsClosed() {
        TestSupport.k8s().namespaces()
                .resource(new NamespaceBuilder().withNewMetadata().withName(NORBAC_NAMESPACE).endMetadata().build())
                .create();
        // Annotated as if it consented: without the RoleBinding the operator cannot
        // even read the ServiceAccount, so consent alone must not be enough.
        createServiceAccount(NORBAC_NAMESPACE, NORBAC_CLIENT, clientCr(NORBAC_CLIENT));
        createOidcClient(NORBAC_CLIENT, NORBAC_NAMESPACE, NORBAC_CLIENT);

        awaitCondition(NORBAC_CLIENT, true, "RBAC denied");

        assertNull(TestSupport.findClient(NORBAC_CLIENT),
                "without the namespace's RoleBinding no Keycloak client may be created (the operator cannot read the ServiceAccount)");
    }

    // --- case 8: consent naming another realm --------------------------------

    @Test
    @Order(8)
    void consentNamingAnotherRealmGrantsNothing() {
        // The value names this client CR, but in the master realm: the workload's consent
        // to one realm must not enrol its identity in another (ADR 0002, Amendment 1).
        createServiceAccount(OTHER_REALM_CLIENT, clientCr(OTHER_REALM_CLIENT, "master"));
        createOidcClient(OTHER_REALM_CLIENT);

        KeycloakOidcClientCr.Condition errors = awaitCondition(OTHER_REALM_CLIENT, true, "does not consent");

        assertNull(TestSupport.findClient(OTHER_REALM_CLIENT),
                "consent for another realm must not create a Keycloak client in this realm (the CR reports: " + errors.getMessage() + ")");

        assertServiceAccountIsRejected(OTHER_REALM_CLIENT);
    }

    // --- case 9: consent without a realm --------------------------------------

    @Test
    @Order(9)
    void consentWithoutARealmGrantsNothing() {
        // A value without the realm could be claimed by a CR pointing the same name at
        // any realm, so it grants nothing and the status must say what the value lacks.
        createServiceAccount(NO_REALM_CLIENT, TestSupport.KEYCLOAK_NAMESPACE + "/" + NO_REALM_CLIENT);
        createOidcClient(NO_REALM_CLIENT);

        KeycloakOidcClientCr.Condition errors =
                awaitCondition(NO_REALM_CLIENT, true, "must name the client as <namespace>/<name>@<realm>");

        assertNull(TestSupport.findClient(NO_REALM_CLIENT),
                "a consent value without the realm must not create a Keycloak client (the CR reports: " + errors.getMessage() + ")");

        assertServiceAccountIsRejected(NO_REALM_CLIENT);
    }

    // --- case 10: withdrawn consent with an invalid desired spec --------------

    @Test
    @Order(10)
    void withdrawnConsentDisablesTheClientEvenWhenTheDesiredSpecIsInvalid() {
        createServiceAccount(INVALID_SPEC_CLIENT, clientCr(INVALID_SPEC_CLIENT));
        createOidcClient(INVALID_SPEC_CLIENT);

        awaitCondition(INVALID_SPEC_CLIENT, false, null);
        assertAppliedServiceAccount(INVALID_SPEC_CLIENT, INVALID_SPEC_CLIENT);
        assertTokenIsAccepted(INVALID_SPEC_CLIENT);

        // Drop auth while keeping the SERVICE_ACCOUNT flow: the CRD admits the update,
        // the server refuses it (a confidential flow requires auth), so nothing is
        // applied and the applied client must stay as it was.
        long invalidGeneration = removeAuth(INVALID_SPEC_CLIENT);
        awaitCondition(INVALID_SPEC_CLIENT, true, null, invalidGeneration);

        JsonNode client = TestSupport.findClient(INVALID_SPEC_CLIENT);
        assertNotNull(client, "the applied client stays managed while the update fails");
        assertTrue(client.path("enabled").asBoolean(false),
                "a server-rejected update must leave the applied client enabled (only a withdrawal may disable it)");

        // The withdrawal must reach the applied client although the desired spec is
        // still the one the server refuses: enforcement follows the applied binding.
        setConsent(INVALID_SPEC_CLIENT, null);

        awaitCondition(INVALID_SPEC_CLIENT, true, "does not consent");

        client = TestSupport.findClient(INVALID_SPEC_CLIENT);
        assertNotNull(client, "the client stays managed");
        assertFalse(client.path("enabled").asBoolean(true),
                "the withdrawn consent must disable the client although the desired spec is invalid");

        assertServiceAccountIsRejected(INVALID_SPEC_CLIENT);
    }

    // --- case 11: migration to another consented ServiceAccount ---------------

    @Test
    @Order(11)
    void afterAMigrationTheWithdrawalOfTheOldServiceAccountsConsentChangesNothing() {
        createServiceAccount(MIGRATION_FROM_SA, clientCr(MIGRATION_CLIENT));
        createServiceAccount(MIGRATION_TO_SA, clientCr(MIGRATION_CLIENT));
        createOidcClient(MIGRATION_CLIENT, TestSupport.ORDERS_NAMESPACE, MIGRATION_FROM_SA);

        awaitCondition(MIGRATION_CLIENT, false, null);
        assertAppliedServiceAccount(MIGRATION_CLIENT, MIGRATION_FROM_SA);
        assertTokenIsAccepted(MIGRATION_FROM_SA);

        long migratedGeneration = switchServiceAccount(MIGRATION_CLIENT, MIGRATION_TO_SA);
        awaitCondition(MIGRATION_CLIENT, false, null, migratedGeneration);

        assertAppliedServiceAccount(MIGRATION_CLIENT, MIGRATION_TO_SA);
        assertEquals("system:serviceaccount:" + TestSupport.ORDERS_NAMESPACE + ":" + MIGRATION_TO_SA,
                TestSupport.findClient(MIGRATION_CLIENT).path("attributes").path("jwt.credential.sub").asText(),
                "the migrated client must be bound to the new ServiceAccount's subject");
        assertTokenIsAccepted(MIGRATION_TO_SA);
        assertTokenIsRejected(MIGRATION_FROM_SA, MIGRATION_CLIENT);

        // The old ServiceAccount withdraws: the operator re-checks the applied binding
        // (the new ServiceAccount) on every poll, so the migration must survive it.
        setConsent(MIGRATION_FROM_SA, null);
        assertMigrationSurvives(MIGRATION_CLIENT, MIGRATION_TO_SA);
        assertTokenIsRejected(MIGRATION_FROM_SA, MIGRATION_CLIENT);
    }

    // --- case 12: CRD validation at admission --------------------------------

    @Test
    @Order(12)
    void theCrdRefusesInvalidAuthCombinationsAtAdmission() {
        createServiceAccount(CRD_SECRET_REF_CLIENT, clientCr(CRD_SECRET_REF_CLIENT));
        createServiceAccount(CRD_NO_REF_CLIENT, clientCr(CRD_NO_REF_CLIENT));

        // Positive control: the same create path admits a valid CR, so the refusals
        // below prove the CRD rules, not a broken payload or client.
        createServiceAccount(CRD_VALID_CLIENT, clientCr(CRD_VALID_CLIENT));
        createOidcClient(CRD_VALID_CLIENT);

        assertAdmissionRefuses(crWithSecretRef(CRD_SECRET_REF_CLIENT),
                "secretRef cannot be used with federated-jwt authentication");
        assertAdmissionRefuses(crWithoutServiceAccountRef(CRD_NO_REF_CLIENT),
                "serviceAccountRef and identityProvider are required with federated-jwt authentication");

        assertNull(TestSupport.k8s().resources(KeycloakOidcClientCr.class)
                        .inNamespace(TestSupport.KEYCLOAK_NAMESPACE).withName(CRD_SECRET_REF_CLIENT).get(),
                "a CR the API server refused must not exist in the cluster");
        assertNull(TestSupport.k8s().resources(KeycloakOidcClientCr.class)
                        .inNamespace(TestSupport.KEYCLOAK_NAMESPACE).withName(CRD_NO_REF_CLIENT).get(),
                "a CR the API server refused must not exist in the cluster");
        assertNull(TestSupport.findClient(CRD_SECRET_REF_CLIENT),
                "a CR refused at admission never reaches Keycloak: no client of that name may exist");
        assertNull(TestSupport.findClient(CRD_NO_REF_CLIENT),
                "a CR refused at admission never reaches Keycloak: no client of that name may exist");
    }

    // --- case 13: no takeover of an existing client ---------------------------

    @Test
    @Order(13)
    void aFederatedCrNeverTakesOverAnExistingClient() {
        // A client created directly through the Admin REST API, the way a realm import
        // or a Keycloak admin leaves one behind: the CR's consent is granted, but the
        // first apply must not rebind that client's identity to the CR's ServiceAccount.
        JsonNode existing = createClientDirectly(TAKEOVER_CLIENT);

        createServiceAccount(TAKEOVER_CLIENT, clientCr(TAKEOVER_CLIENT));
        createOidcClient(TAKEOVER_CLIENT);

        KeycloakOidcClientCr.Condition errors =
                awaitCondition(TAKEOVER_CLIENT, true, "already exists and was not created by this CR");

        JsonNode after = TestSupport.findClient(TAKEOVER_CLIENT);
        assertNotNull(after, "the pre-existing client must stay in the realm");
        assertEquals(existing.path("id").asText(), after.path("id").asText(),
                "the pre-existing client must be the untouched one");
        assertEquals(existing.path("attributes"), after.path("attributes"),
                "the pre-existing client's attributes must be unchanged (the CR reports: " + errors.getMessage() + ")");
        assertNull(after.path("attributes").path("jwt.credential.sub").asText(null),
                "the pre-existing client must carry no federated subject");

        // Positive control first. Two rejections, each with its own error code: naming the
        // pre-existing client, the client refuses an assertion it was never configured for
        // (unauthorized_client); without a client_id the federated lookup finds no client
        // bound to this ServiceAccount's subject (invalid_client).
        TestSupport.assertMatchingSubjectIsAccepted();
        String assertion = TestSupport.serviceAccountToken(TestSupport.ORDERS_NAMESPACE, TAKEOVER_CLIENT);
        TestSupport.Response namedClient = TestSupport.clientCredentialsGrant(assertion, TAKEOVER_CLIENT);
        assertEquals(401, namedClient.status(),
                "the CR's ServiceAccount token must not obtain a grant from the pre-existing client (the positive control passed)");
        assertEquals("unauthorized_client", namedClient.error(),
                "the OAuth error for a client that does not accept federated assertions is unauthorized_client");
        TestSupport.Response unnamedClient = TestSupport.clientCredentialsGrant(assertion, null);
        assertEquals(401, unnamedClient.status(),
                "no client may accept the CR's ServiceAccount subject while the takeover is refused");
        assertEquals("invalid_client", unnamedClient.error(),
                "the OAuth error for an unmatched federated subject is invalid_client");
    }

    // --- helpers --------------------------------------------------------------

    /** The consent value that names the client CR <namespace>/<name> in the given realm. */
    private static String clientCr(String name, String realm) {
        return TestSupport.KEYCLOAK_NAMESPACE + "/" + name + "@" + realm;
    }

    /** The consent value that names the client CR <namespace>/<name>@<realm> (Amendment 1). */
    private static String clientCr(String name) {
        return clientCr(name, TestSupport.REALM);
    }

    private static void createServiceAccount(String name, String consentValue) {
        createServiceAccount(TestSupport.ORDERS_NAMESPACE, name, consentValue);
    }

    private static void createServiceAccount(String namespace, String name, String consentValue) {
        ObjectMeta metadata = new ObjectMetaBuilder().withName(name).withNamespace(namespace).build();
        if (consentValue != null) {
            metadata.setAnnotations(java.util.Map.of(CONSENT_ANNOTATION, consentValue));
        }
        TestSupport.k8s().serviceAccounts().inNamespace(namespace)
                .resource(new ServiceAccountBuilder().withMetadata(metadata).build()).create();
    }

    private static void setConsent(String name, String consentValue) {
        // edit() replaces with exactly the returned object: the annotation must be set
        // or gone, not merged.
        TestSupport.k8s().serviceAccounts().inNamespace(TestSupport.ORDERS_NAMESPACE).withName(name)
                .edit(serviceAccount -> {
                    ServiceAccountBuilder builder = new ServiceAccountBuilder(serviceAccount);
                    if (consentValue == null) {
                        builder.editMetadata().removeFromAnnotations(CONSENT_ANNOTATION).endMetadata();
                    } else {
                        builder.editMetadata().addToAnnotations(CONSENT_ANNOTATION, consentValue).endMetadata();
                    }
                    return builder.build();
                });
    }

    private static void createOidcClient(String name) {
        createOidcClient(name, TestSupport.ORDERS_NAMESPACE, name);
    }

    private static void createOidcClient(String name, String serviceAccountNamespace, String serviceAccountName) {
        TestSupport.k8s().resources(KeycloakOidcClientCr.class)
                .inNamespace(TestSupport.KEYCLOAK_NAMESPACE)
                .resource(oidcClientCr(name, serviceAccountNamespace, serviceAccountName)).create();
    }

    private static KeycloakOidcClientCr oidcClientCr(String name, String serviceAccountNamespace,
            String serviceAccountName) {
        KeycloakOidcClientCr cr = new KeycloakOidcClientCr();
        cr.setMetadata(new ObjectMetaBuilder()
                .withName(name).withNamespace(TestSupport.KEYCLOAK_NAMESPACE).build());
        KeycloakOidcClientCr.Spec spec = new KeycloakOidcClientCr.Spec();
        spec.setKeycloakCRName("keycloak");
        spec.setRealm(TestSupport.REALM);
        KeycloakOidcClientCr.Client client = new KeycloakOidcClientCr.Client();
        // Explicit: without it the Admin API v2 client lands disabled, and disabled
        // clients are excluded from the federated lookup.
        client.setEnabled(true);
        client.setLoginFlows(List.of("SERVICE_ACCOUNT"));
        KeycloakOidcClientCr.Auth auth = new KeycloakOidcClientCr.Auth();
        auth.setMethod("federated-jwt");
        auth.setIdentityProvider("kubernetes");
        KeycloakOidcClientCr.ServiceAccountRef reference = new KeycloakOidcClientCr.ServiceAccountRef();
        reference.setNamespace(serviceAccountNamespace);
        reference.setName(serviceAccountName);
        auth.setServiceAccountRef(reference);
        client.setAuth(auth);
        spec.setClient(client);
        cr.setSpec(spec);
        return cr;
    }

    /** federated-jwt with a secretRef: the combination the CRD refuses, secret and all. */
    private static KeycloakOidcClientCr crWithSecretRef(String name) {
        KeycloakOidcClientCr cr = oidcClientCr(name, TestSupport.ORDERS_NAMESPACE, name);
        SecretKeySelector secretRef = new SecretKeySelector();
        secretRef.setName("no-such-secret");
        secretRef.setKey("clientSecret");
        cr.getSpec().getClient().getAuth().setSecretRef(secretRef);
        return cr;
    }

    /** federated-jwt without a serviceAccountRef: no workload identity to bind. */
    private static KeycloakOidcClientCr crWithoutServiceAccountRef(String name) {
        KeycloakOidcClientCr cr = oidcClientCr(name, TestSupport.ORDERS_NAMESPACE, name);
        cr.getSpec().getClient().getAuth().setServiceAccountRef(null);
        return cr;
    }

    /**
     * Applies the edit and returns the generation the update produces: the waits after
     * a CR edit must tell that update's status from the previous one's.
     */
    private static long editOidcClient(String name, Consumer<KeycloakOidcClientCr> edit) {
        AtomicReference<Long> generation = new AtomicReference<>();
        TestSupport.k8s().resources(KeycloakOidcClientCr.class)
                .inNamespace(TestSupport.KEYCLOAK_NAMESPACE).withName(name)
                .edit(cr -> {
                    edit.accept(cr);
                    generation.set(cr.getMetadata().getGeneration() + 1);
                    return cr;
                });
        return generation.get();
    }

    /** Switches the CR to another ServiceAccount; a valid update the operator applies. */
    private static long switchServiceAccount(String name, String serviceAccountName) {
        return editOidcClient(name,
                cr -> cr.getSpec().getClient().getAuth().getServiceAccountRef().setName(serviceAccountName));
    }

    /** Removes auth while keeping the SERVICE_ACCOUNT flow; the server refuses the update. */
    private static long removeAuth(String name) {
        return editOidcClient(name, cr -> cr.getSpec().getClient().setAuth(null));
    }

    /**
     * Waits until the CR's HasErrors condition (the operator's only error condition,
     * see KeycloakClientStatusCondition) matches the expectation, optionally requiring
     * the message to contain the given text or the condition to belong to the given
     * generation, and returns the observed condition.
     */
    private static KeycloakOidcClientCr.Condition awaitCondition(String clientCrName, boolean hasErrors,
            String expectedInMessage) {
        return awaitCondition(clientCrName, hasErrors, expectedInMessage, null);
    }

    private static KeycloakOidcClientCr.Condition awaitCondition(String clientCrName, boolean hasErrors,
            String expectedInMessage, Long observedGeneration) {
        String what = "the KeycloakOIDCClient " + TestSupport.KEYCLOAK_NAMESPACE + "/" + clientCrName
                + " to report HasErrors=" + hasErrors
                + (observedGeneration == null ? "" : " at generation " + observedGeneration)
                + (expectedInMessage == null ? "" : " with a message containing '" + expectedInMessage + "'");
        AtomicReference<KeycloakOidcClientCr.Condition> observed = new AtomicReference<>();
        TestSupport.await(what, RECONCILE_TIMEOUT, RECONCILE_POLL, () -> {
            KeycloakOidcClientCr.Condition condition = hasErrorsCondition(clientCrName);
            if (condition == null || conditionMatches(condition) != hasErrors) {
                return false;
            }
            if (observedGeneration != null && (condition.getObservedGeneration() == null
                    || condition.getObservedGeneration() < observedGeneration)) {
                return false;
            }
            if (expectedInMessage != null
                    && (condition.getMessage() == null || !condition.getMessage().contains(expectedInMessage))) {
                return false;
            }
            observed.set(condition);
            return true;
        });
        return observed.get();
    }

    private static KeycloakOidcClientCr.Condition hasErrorsCondition(String clientCrName) {
        KeycloakOidcClientCr cr = TestSupport.k8s().resources(KeycloakOidcClientCr.class)
                .inNamespace(TestSupport.KEYCLOAK_NAMESPACE).withName(clientCrName).get();
        if (cr == null || cr.getStatus() == null) {
            return null;
        }
        return cr.getStatus().getConditions().stream()
                .filter(c -> "HasErrors".equals(c.getType())).findFirst().orElse(null);
    }

    /** The condition status is a "True"/"False" string (StatusCondition in the operator). */
    private static boolean conditionMatches(KeycloakOidcClientCr.Condition condition) {
        return condition.getStatus() != null && Boolean.parseBoolean(condition.getStatus().trim());
    }

    /** The status records the ServiceAccount the operator last applied the client with. */
    private static void assertAppliedServiceAccount(String clientCrName, String serviceAccount) {
        KeycloakOidcClientCr cr = TestSupport.k8s().resources(KeycloakOidcClientCr.class)
                .inNamespace(TestSupport.KEYCLOAK_NAMESPACE).withName(clientCrName).get();
        assertNotNull(cr, "the KeycloakOIDCClient must exist");
        KeycloakOidcClientCr.AppliedServiceAccount applied = cr.getStatus().getAppliedServiceAccount();
        assertNotNull(applied, "the status must record the applied ServiceAccount");
        assertEquals(TestSupport.ORDERS_NAMESPACE, applied.getNamespace(), "the applied binding's namespace");
        assertEquals(serviceAccount, applied.getName(),
                "the status must name the ServiceAccount the client was applied with");
    }

    /**
     * Samples the migrated client for longer than the deployment's poll interval and the
     * operator's error retry: the operator reconciles several times while the old
     * ServiceAccount's consent is gone, and each reconcile must leave the client bound
     * to the new ServiceAccount alone.
     */
    private static void assertMigrationSurvives(String clientCrName, String serviceAccount) {
        long deadline = System.nanoTime() + STABILITY_WINDOW.toNanos();
        while (true) {
            KeycloakOidcClientCr.Condition errors = hasErrorsCondition(clientCrName);
            assertTrue(errors == null || !conditionMatches(errors),
                    "the withdrawal of the old ServiceAccount's consent must not surface as an error: "
                            + (errors == null ? null : errors.getMessage()));
            assertAppliedServiceAccount(clientCrName, serviceAccount);

            JsonNode client = TestSupport.findClient(clientCrName);
            assertNotNull(client, "the migrated client must stay managed");
            assertTrue(client.path("enabled").asBoolean(false),
                    "the migrated client must stay enabled while the old ServiceAccount's consent is withdrawn");
            assertEquals("system:serviceaccount:" + TestSupport.ORDERS_NAMESPACE + ":" + serviceAccount,
                    client.path("attributes").path("jwt.credential.sub").asText(),
                    "the migrated client must stay bound to the new ServiceAccount's subject");

            assertTokenIsAccepted(serviceAccount);

            if (System.nanoTime() >= deadline) {
                return;
            }
            try {
                Thread.sleep(RECONCILE_POLL.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while sampling the migrated client", e);
            }
        }
    }

    /**
     * The positive counterpart of the rejection assertion: this ServiceAccount's token
     * must obtain a grant while it consents and the client is bound to it.
     */
    private static void assertTokenIsAccepted(String serviceAccount) {
        TestSupport.Response grant = TestSupport.clientCredentialsGrant(
                TestSupport.serviceAccountToken(TestSupport.ORDERS_NAMESPACE, serviceAccount), null);
        assertTrue(grant.isOk(),
                "the token of " + serviceAccount + " must be accepted (status " + grant.status() + ")");
    }

    /**
     * The shared rejection assertion: the positive control first, then the
     * ServiceAccount's token must fail with exactly invalid_client. Status and error
     * code only: the body of an unexpectedly successful grant would carry a token.
     */
    private static void assertServiceAccountIsRejected(String serviceAccount) {
        assertTokenIsRejected(serviceAccount, serviceAccount);
    }

    /** The rejection assertion for a client whose name differs from the ServiceAccount's. */
    private static void assertTokenIsRejected(String serviceAccount, String clientId) {
        TestSupport.assertMatchingSubjectIsAccepted();

        String assertion = TestSupport.serviceAccountToken(TestSupport.ORDERS_NAMESPACE, serviceAccount);
        TestSupport.Response grant = TestSupport.clientCredentialsGrant(assertion, clientId);

        assertEquals(401, grant.status(),
                "the token of " + serviceAccount + " must be rejected (the positive control passed)");
        assertEquals("invalid_client", grant.error(),
                "the OAuth error for a ServiceAccount without usable consent is invalid_client");
    }

    /** The API server's admission refusal: HTTP 422 naming the violated CRD rule. */
    private static void assertAdmissionRefuses(KeycloakOidcClientCr cr, String ruleMessage) {
        KubernetesClientException refusal = assertThrows(KubernetesClientException.class,
                () -> TestSupport.k8s().resources(KeycloakOidcClientCr.class)
                        .inNamespace(TestSupport.KEYCLOAK_NAMESPACE).resource(cr).create(),
                "the API server must refuse the KeycloakOIDCClient " + cr.getMetadata().getName());
        assertEquals(422, refusal.getCode(),
                "an invalid KeycloakOIDCClient is refused with HTTP 422, not " + refusal.getCode());
        assertTrue(refusal.getMessage() != null && refusal.getMessage().contains(ruleMessage),
                "the refusal must name the CRD rule (expected it to contain '" + ruleMessage + "', got: "
                        + refusal.getMessage() + ")");
    }

    /** The Admin REST API's realm path, reached with the initial admin the harness may use. */
    private static String realmAdminUrl(String path) {
        return TestSupport.KEYCLOAK_URL + "/admin/realms/" + TestSupport.REALM + path;
    }

    /**
     * Creates a plain confidential client directly through the Admin REST API, the way a
     * realm import or a Keycloak admin would, and returns its full representation: the
     * takeover target, whose marker attribute the unchanged comparison relies on.
     */
    private static JsonNode createClientDirectly(String clientId) {
        String representation = "{\"clientId\":\"" + clientId + "\""
                + ",\"name\":\"takeover target\""
                + ",\"description\":\"created directly, not by the operator\""
                + ",\"enabled\":true"
                + ",\"attributes\":{\"poc.origin\":\"created directly\"}}";
        TestSupport.Response created = TestSupport.postWithBearer(
                realmAdminUrl("/clients"), TestSupport.adminBearer(), representation);
        assertEquals(201, created.status(),
                "the direct client creation must succeed (status " + created.status() + ")");

        JsonNode full = TestSupport.findClient(clientId);
        assertNotNull(full, "the directly created client must exist in the realm");
        return full;
    }

    /** Deletes the client the operator never owned; its CR must be gone first, or the operator creates its own. */
    private static void deleteClientDirectly(String clientId) {
        JsonNode client = TestSupport.findClient(clientId);
        if (client == null) {
            return;
        }
        TestSupport.Response deleted = TestSupport.deleteWithBearer(
                realmAdminUrl("/clients/" + client.path("id").asText()), TestSupport.adminBearer());
        assertTrue(deleted.status() == 204 || deleted.isOk(),
                "the direct client deletion must succeed (status " + deleted.status() + ")");
    }

    private static void deleteOidcClient(String name) {
        var resource = TestSupport.k8s().resources(KeycloakOidcClientCr.class)
                .inNamespace(TestSupport.KEYCLOAK_NAMESPACE).withName(name);
        if (resource.get() == null) {
            return;
        }
        resource.delete();
        TestSupport.await("the deletion of the KeycloakOIDCClient " + TestSupport.KEYCLOAK_NAMESPACE + "/" + name
                + " (the operator deletes the Keycloak client before removing the finalizer)",
                RECONCILE_TIMEOUT, RECONCILE_POLL, () -> resource.get() == null);
    }
}
