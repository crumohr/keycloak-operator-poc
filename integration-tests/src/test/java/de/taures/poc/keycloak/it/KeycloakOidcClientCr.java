/*
 * The KeycloakOIDCClient CR as the tests use it: enough of the v2alpha1 schema to
 * create a federated-jwt client bound to a ServiceAccount, to offer the API server
 * the auth combinations the CRD refuses, and the status the operator reports
 * (KeycloakClientStatusCondition: type, status, message; the applied ServiceAccount).
 *
 * A local type instead of the operator's classes on purpose: the tests read the CRD
 * from the cluster, they do not import the operator's serialization.
 */
package de.taures.poc.keycloak.it;

import java.util.ArrayList;
import java.util.List;

import io.fabric8.kubernetes.api.model.Namespaced;
import io.fabric8.kubernetes.api.model.SecretKeySelector;
import io.fabric8.kubernetes.client.CustomResource;
import io.fabric8.kubernetes.model.annotation.Group;
import io.fabric8.kubernetes.model.annotation.Kind;
import io.fabric8.kubernetes.model.annotation.Version;

@Group("k8s.keycloak.org")
@Version("v2alpha1")
@Kind("KeycloakOIDCClient")
public class KeycloakOidcClientCr extends CustomResource<KeycloakOidcClientCr.Spec, KeycloakOidcClientCr.Status>
        implements Namespaced {

    public static class Spec {
        private String keycloakCRName;
        private String realm;
        private Client client;

        public String getKeycloakCRName() {
            return keycloakCRName;
        }

        public void setKeycloakCRName(String keycloakCRName) {
            this.keycloakCRName = keycloakCRName;
        }

        public String getRealm() {
            return realm;
        }

        public void setRealm(String realm) {
            this.realm = realm;
        }

        public Client getClient() {
            return client;
        }

        public void setClient(Client client) {
            this.client = client;
        }
    }

    public static class Client {
        private Boolean enabled;
        private List<String> loginFlows = new ArrayList<>();
        private Auth auth;

        public Boolean getEnabled() {
            return enabled;
        }

        public void setEnabled(Boolean enabled) {
            this.enabled = enabled;
        }

        public List<String> getLoginFlows() {
            return loginFlows;
        }

        public void setLoginFlows(List<String> loginFlows) {
            this.loginFlows = loginFlows;
        }

        public Auth getAuth() {
            return auth;
        }

        public void setAuth(Auth auth) {
            this.auth = auth;
        }
    }

    public static class Auth {
        private String method;
        private String identityProvider;
        private ServiceAccountRef serviceAccountRef;
        private SecretKeySelector secretRef;

        public String getMethod() {
            return method;
        }

        public void setMethod(String method) {
            this.method = method;
        }

        public String getIdentityProvider() {
            return identityProvider;
        }

        public void setIdentityProvider(String identityProvider) {
            this.identityProvider = identityProvider;
        }

        public ServiceAccountRef getServiceAccountRef() {
            return serviceAccountRef;
        }

        public void setServiceAccountRef(ServiceAccountRef serviceAccountRef) {
            this.serviceAccountRef = serviceAccountRef;
        }

        public SecretKeySelector getSecretRef() {
            return secretRef;
        }

        public void setSecretRef(SecretKeySelector secretRef) {
            this.secretRef = secretRef;
        }
    }

    public static class ServiceAccountRef {
        private String name;
        private String namespace;

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public String getNamespace() {
            return namespace;
        }

        public void setNamespace(String namespace) {
            this.namespace = namespace;
        }
    }

    public static class Status {
        private String uuid;
        private Long observedGeneration;
        private String hash;
        private AppliedServiceAccount appliedServiceAccount;
        private List<Condition> conditions = new ArrayList<>();

        public String getUuid() {
            return uuid;
        }

        public void setUuid(String uuid) {
            this.uuid = uuid;
        }

        public Long getObservedGeneration() {
            return observedGeneration;
        }

        public void setObservedGeneration(Long observedGeneration) {
            this.observedGeneration = observedGeneration;
        }

        public String getHash() {
            return hash;
        }

        public void setHash(String hash) {
            this.hash = hash;
        }

        public AppliedServiceAccount getAppliedServiceAccount() {
            return appliedServiceAccount;
        }

        public void setAppliedServiceAccount(AppliedServiceAccount appliedServiceAccount) {
            this.appliedServiceAccount = appliedServiceAccount;
        }

        public List<Condition> getConditions() {
            return conditions;
        }

        public void setConditions(List<Condition> conditions) {
            this.conditions = conditions;
        }
    }

    /** The ServiceAccount the operator last applied the client with; its consent is re-checked. */
    public static class AppliedServiceAccount {
        private String namespace;
        private String name;

        public String getNamespace() {
            return namespace;
        }

        public void setNamespace(String namespace) {
            this.namespace = namespace;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }
    }

    public static class Condition {
        private String type;
        private String status;
        private String message;
        private String lastTransitionTime;
        private Long observedGeneration;

        public String getType() {
            return type;
        }

        public void setType(String type) {
            this.type = type;
        }

        public String getStatus() {
            return status;
        }

        public void setStatus(String status) {
            this.status = status;
        }

        public String getMessage() {
            return message;
        }

        public void setMessage(String message) {
            this.message = message;
        }

        public String getLastTransitionTime() {
            return lastTransitionTime;
        }

        public void setLastTransitionTime(String lastTransitionTime) {
            this.lastTransitionTime = lastTransitionTime;
        }

        public Long getObservedGeneration() {
            return observedGeneration;
        }

        public void setObservedGeneration(Long observedGeneration) {
            this.observedGeneration = observedGeneration;
        }
    }
}
