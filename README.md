# Keycloak Channel Access Restriction

A proof-of-concept demonstrating **IAM-enforced channel access restriction** using Keycloak's built-in authenticators. Conditional authentication flows deny token issuance to users lacking channel-specific client roles -- no application-level enforcement needed, no custom Keycloak SPIs required.

**Stack:** Keycloak 26.5.0 | Spring Boot 3.4.13 | Docker Compose

![IAM-Enforced Channel Access Restriction](images/channel-access-restriction.png)

## Prerequisites

- **Docker** and **Docker Compose v2** -- to run Keycloak and the Spring Boot applications (Java and Maven are handled inside the containers)
- **curl** -- to execute the demo API calls
- **jq** -- to parse JSON responses and extract access tokens
- **Web browser** -- to test the WebUI login flow

## The Problem

A microservice architecture serves multiple input channels:

- **WebUI** -- internal web application (Authorization Code flow)
- **API** -- external API for integrations (ROPC flow)

Authentication is handled via OAuth2 Bearer tokens issued by Keycloak.

**Requirement:** Administrators need the ability to restrict specific users to specific channels. User A may only access via WebUI, User B via API, User C via both. The restriction must be enforced at authentication time, not just at the UI level.

## Why Not Client Policies?

Keycloak Client Policies (introduced in Keycloak 15+) are designed to enforce **client configuration policies** -- they govern how OAuth2/OIDC clients are registered and configured, not which users can use which clients.

Specifically, Client Policies:

- Define rules about client settings (e.g., require PKCE, enforce specific redirect URIs, mandate mTLS)
- Are evaluated during client registration, authentication flows, and token requests
- Operate at the **client level**, not the **user level**
- Have no mechanism to say "User X is allowed to authenticate through Client Y"

They solve a different problem: ensuring clients comply with organizational security standards.

## The Solution: Conditional Authentication Flows

Each channel has a dedicated Keycloak client. A conditional authentication flow using **built-in Keycloak authenticators** checks whether the user holds the required client role before issuing a token.

Two built-in authenticators make this possible -- no custom code required:

- **Condition - User Role** -- evaluates whether the user holds a specific role, with support for client roles and negation
- **Deny Access** -- stops the authentication flow and returns an access-denied error

### How It Works

A conditional sub-flow is added after standard authentication (username/password or SSO). Inside the sub-flow:

1. **Condition - User Role** checks for the `channel-access` role on the specific channel client, with `negate = true` (matches users who do **not** have the role)
2. **Deny Access** fires only when the condition matches (user lacks the role), returning a configurable error message

### What Happens at Runtime

**WebUI login (browser flow):**

1. User opens the WebUI and is redirected to Keycloak's login page
2. User enters username and password
3. Keycloak checks: does this user have the `channel-access` role on `webui-client`?
4. **Yes** -- Keycloak issues an authorization code, login succeeds
5. **No** -- Keycloak displays "You are not permitted to access this channel", no token is issued

![Keycloak browser flow configuration](images/keycloak-webui-browser-flow.png)

**API call (direct grant / ROPC flow):**

1. Client sends username + password to Keycloak's token endpoint via `api-client`
2. Keycloak validates the credentials
3. Keycloak checks: does this user have the `channel-access` role on `api-client`?
4. **Yes** -- Keycloak returns an access token
5. **No** -- Keycloak returns `{"error": "invalid_grant"}`, no token is issued

![Keycloak direct grant flow configuration](images/keycloak-api-direct-grant-flow.png)

### One Flow Per Client

The `Condition - User Role` authenticator requires **hardcoding the client ID** in its configuration -- it does not dynamically resolve the current client. This means a separate flow is needed for each channel client:

| Flow Name                      | Client Override | Checks Role On |
|--------------------------------|-----------------|----------------|
| `channel-webui-browser-flow`   | `webui-client`  | `webui-client`  |
| `channel-api-ropc-flow`        | `api-client`    | `api-client`    |

Each client gets a flow override in **Client > Settings > Advanced**, pointing to its dedicated flow. This ensures the channel-access check only applies to channel clients and does not affect other clients in the realm.

### Error Responses

- **Browser flow (Authorization Code):** Keycloak displays its standard access-denied error page with the configured message. No authorization code is issued.
- **Direct Grant (ROPC):** The token endpoint returns:

```json
{"error": "invalid_grant", "error_description": "Invalid user credentials"}
```

### User Management

| Action | Method |
|--------|--------|
| Grant a user access to WebUI | Assign `webui-client/channel-access` role to user |
| Revoke API access | Remove `api-client/channel-access` role from user |
| Grant a group access to both channels | Assign both client roles to the group |
| Audit channel assignments | Query role mappings via Keycloak Admin API |

## Quick Start

```bash
docker compose up --build
```

Wait for all three services to become healthy. Keycloak starts first; the Spring Boot applications wait for its health check before starting.

| Service  | URL                                    | Purpose                          |
|----------|----------------------------------------|----------------------------------|
| Keycloak | http://localhost:8080                   | Identity provider, admin console |
| WebUI    | http://localhost:8081                   | Browser-based OAuth2 login       |
| REST API | http://localhost:8082/api/resource      | Protected resource endpoint      |

Quick check -- this should return `"myrealm"`:

```bash
curl -s http://localhost:8080/realms/myrealm | jq .realm
```

### Test Users

All users have the password `password`.

| Username    | webui-client role  | api-client role    | Can access WebUI | Can access API |
|-------------|--------------------|--------------------|------------------|----------------|
| webui-user  | channel-access     | (none)             | Yes              | No             |
| api-user    | (none)             | channel-access     | No               | Yes            |
| both-user   | channel-access     | channel-access     | Yes              | Yes            |

## Demo Walkthrough

### As webui-user

This user has the `channel-access` role on `webui-client` but **not** on `api-client`.

**Authorized: WebUI login**

1. Open http://localhost:8081 in your browser.
2. Keycloak's login page appears. Enter `webui-user` / `password`.
3. After successful login, the WebUI home page displays the username, roles, and the `resource_access` claim showing the `channel-access` role under `webui-client`.

**Denied: ROPC via api-client**

```bash
curl -s -X POST \
  http://localhost:8080/realms/myrealm/protocol/openid-connect/token \
  -H "Content-Type: application/x-www-form-urlencoded" \
  -d "grant_type=password" \
  -d "client_id=api-client" \
  -d "client_secret=secret" \
  -d "username=webui-user" \
  -d "password=password"
```

Expected response (HTTP 401):

```json
{"error":"invalid_grant","error_description":"Invalid user credentials"}
```

The `api-client` custom direct grant flow checks for the `channel-access` client role. `webui-user` lacks this role on `api-client`, so Keycloak's Deny Access authenticator rejects the authentication.

### As api-user

This user has the `channel-access` role on `api-client` but **not** on `webui-client`.

**Authorized: REST API via ROPC**

```bash
# Step 1: Obtain an access token
ACCESS_TOKEN=$(curl -s -X POST \
  http://localhost:8080/realms/myrealm/protocol/openid-connect/token \
  -H "Content-Type: application/x-www-form-urlencoded" \
  -d "grant_type=password" \
  -d "client_id=api-client" \
  -d "client_secret=secret" \
  -d "username=api-user" \
  -d "password=password" | jq -r '.access_token')

# Step 2: Call the protected API
curl -s http://localhost:8082/api/resource \
  -H "Authorization: Bearer $ACCESS_TOKEN"
```

Expected response:

```json
{"message":"Hello api-user, you have channel access"}
```

The API application validates the JWT signature but performs **no role checking**. If the token is valid, the request is authorized. The channel restriction happened at token issuance.

> **Note:** In production, the backend should also validate the `aud` (audience) and `azp` (authorized party) claims to ensure the token was issued for the intended client. This prevents token replay across clients. This validation is out of scope for this demo.

**Denied: WebUI login**

1. Open http://localhost:8081 in an incognito window.
2. Enter `api-user` / `password`.
3. Keycloak displays an error page: **"You are not permitted to access this channel"**.

The user never reaches the Spring Boot application -- Keycloak stops them during the browser authentication flow.

### As both-user

This user has the `channel-access` role on **both** clients, demonstrating the additive role model.

**Authorized: WebUI login** -- Log in at http://localhost:8081 with `both-user` / `password`. The home page shows `channel-access` under both `webui-client` and `api-client`.

**Authorized: REST API via ROPC**

```bash
ACCESS_TOKEN=$(curl -s -X POST \
  http://localhost:8080/realms/myrealm/protocol/openid-connect/token \
  -H "Content-Type: application/x-www-form-urlencoded" \
  -d "grant_type=password" \
  -d "client_id=api-client" \
  -d "client_secret=secret" \
  -d "username=both-user" \
  -d "password=password" | jq -r '.access_token')

curl -s http://localhost:8082/api/resource \
  -H "Authorization: Bearer $ACCESS_TOKEN"
```

Expected: `{"message":"Hello both-user, you have channel access"}`

### Admin Operations

This section demonstrates the full access lifecycle using the Keycloak Admin REST API: create a user, grant a client role, verify access, revoke the role, and verify denial.

**Get an admin token**

```bash
ADMIN_TOKEN=$(curl -s -X POST \
  http://localhost:8080/realms/master/protocol/openid-connect/token \
  -H "Content-Type: application/x-www-form-urlencoded" \
  -d "grant_type=password" \
  -d "client_id=admin-cli" \
  -d "username=admin" \
  -d "password=admin" | jq -r '.access_token')
```

> Admin tokens have a short lifespan (typically 60 seconds). Re-run this command if subsequent calls fail with HTTP 401.

**Create a new test user**

```bash
curl -s -X POST \
  http://localhost:8080/admin/realms/myrealm/users \
  -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{
    "username": "new-user",
    "enabled": true,
    "credentials": [{"type": "password", "value": "password", "temporary": false}]
  }'
```

**Look up UUIDs**

```bash
CLIENT_UUID=$(curl -s \
  "http://localhost:8080/admin/realms/myrealm/clients?clientId=api-client" \
  -H "Authorization: Bearer $ADMIN_TOKEN" | jq -r '.[0].id')

ROLE_REP=$(curl -s \
  "http://localhost:8080/admin/realms/myrealm/clients/$CLIENT_UUID/roles/channel-access" \
  -H "Authorization: Bearer $ADMIN_TOKEN")

USER_ID=$(curl -s \
  "http://localhost:8080/admin/realms/myrealm/users?username=new-user&exact=true" \
  -H "Authorization: Bearer $ADMIN_TOKEN" | jq -r '.[0].id')
```

**Grant the channel-access role**

```bash
curl -s -X POST \
  "http://localhost:8080/admin/realms/myrealm/users/$USER_ID/role-mappings/clients/$CLIENT_UUID" \
  -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H "Content-Type: application/json" \
  -d "[$ROLE_REP]"
```

**Verify access**

```bash
ACCESS_TOKEN=$(curl -s -X POST \
  http://localhost:8080/realms/myrealm/protocol/openid-connect/token \
  -H "Content-Type: application/x-www-form-urlencoded" \
  -d "grant_type=password" \
  -d "client_id=api-client" \
  -d "client_secret=secret" \
  -d "username=new-user" \
  -d "password=password" | jq -r '.access_token')

curl -s http://localhost:8082/api/resource \
  -H "Authorization: Bearer $ACCESS_TOKEN"
```

Expected: `{"message":"Hello new-user, you have channel access"}`

**Revoke the role and verify denial**

```bash
curl -s -X DELETE \
  "http://localhost:8080/admin/realms/myrealm/users/$USER_ID/role-mappings/clients/$CLIENT_UUID" \
  -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H "Content-Type: application/json" \
  -d "[$ROLE_REP]"

curl -s -X POST \
  http://localhost:8080/realms/myrealm/protocol/openid-connect/token \
  -H "Content-Type: application/x-www-form-urlencoded" \
  -d "grant_type=password" \
  -d "client_id=api-client" \
  -d "client_secret=secret" \
  -d "username=new-user" \
  -d "password=password"
```

Expected (HTTP 401): `{"error":"invalid_grant","error_description":"Invalid user credentials"}`

Role revocation takes effect immediately.

### What Each Scenario Proves

- **Authorized access:** Users with the correct `channel-access` client role authenticate successfully. The custom flows pass the conditional role check and proceed normally.
- **Denied access:** Users without the required role are stopped at Keycloak before reaching the application. No token is ever issued.
- **Additive role model:** Roles are per-client. A user can hold `channel-access` on multiple clients, granting access to multiple channels independently.
- **Dynamic control:** Channel access can be granted and revoked at runtime through the Admin REST API. No application redeployment needed. Changes take effect immediately.

## Project Structure

```
.
+-- docker-compose.yml              # Keycloak + WebUI + API services
+-- keycloak/
|   +-- realm-export.json           # Pre-configured realm with clients, flows, users
+-- webui-app/                      # Spring Boot OAuth2 client (Authorization Code)
|   +-- pom.xml
|   +-- Dockerfile
|   +-- src/main/java/.../webui/
|   |   +-- WebuiApplication.java
|   |   +-- SecurityConfig.java
|   |   +-- HomeController.java
|   +-- src/main/resources/
|       +-- application.yml
|       +-- templates/home.html
+-- api-app/                        # Spring Boot OAuth2 resource server (JWT)
|   +-- pom.xml
|   +-- Dockerfile
|   +-- src/main/java/.../api/
|   |   +-- ApiApplication.java
|   |   +-- SecurityConfig.java
|   |   +-- ResourceController.java
|   +-- src/main/resources/
|       +-- application.yml
+-- images/
|   +-- channel-access-restriction.png  # Architecture diagram
```

## Considerations

### Pros

- Enforcement is fully in the IAM -- no token is issued for unauthorized channels
- **No custom code** -- uses only built-in Keycloak authenticators, eliminating SPI maintenance
- BFF does not need channel-access logic; it only validates token signatures as usual
- Clear separation of concerns: Keycloak owns authorization, BFF owns routing
- Standard Keycloak admin tools for role assignment
- **Upgrade-safe** -- built-in authenticators are maintained by the Keycloak project

### Cons

- Requires **one flow per channel client** due to the hardcoded client ID in `Condition - User Role`
- Custom flows must be maintained across Keycloak upgrades (though the authenticators themselves are built-in)
- Debugging authentication failures requires Keycloak server log access
- HTTP error responses use Keycloak's standard codes (no custom `403` status)

### Risks and Mitigations

| Risk | Mitigation |
|------|------------|
| Flow duplication becomes unwieldy as channels grow | Consider a custom authenticator SPI that dynamically resolves the current client |
| Misconfigured flow locks out users | Test flow changes in a non-production realm first; keep the default browser flow as a fallback |
| Role not assigned to new users | Use default roles or group-based assignment; automate via Admin API |
| Conditional sub-flow misconfigured | Use Keycloak's realm export/import to version-control flow definitions |

## Disclaimer

This project is a proof-of-concept for educational purposes only. It is not intended for production use. Notable simplifications include the use of the Resource Owner Password Credentials (ROPC) grant type, which is deprecated in OAuth 2.1 and should not be used in production systems. Backend token validation is intentionally minimal (see note in the demo walkthrough).

This software is provided "as-is" without warranty of any kind. Use at your own risk.

## License

[MIT](LICENSE)
