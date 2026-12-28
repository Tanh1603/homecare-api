package com.homecare.provider.organization.service;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;

import com.homecare.common.error.DomainException;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.oauth2.jwt.Jwt;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.common.web.CorrelationIdSupport;
import com.homecare.common.web.servlet.ServletApiResponseFactory;
import com.homecare.provider.config.ProviderAuthProperties;
import com.homecare.provider.organization.controller.AdminUserController;
import com.homecare.provider.organization.dto.OrganizationDtos;
import com.homecare.provider.organization.entity.ProviderOutboxEventEntity;
import com.homecare.provider.organization.repository.ProviderOutboxEventRepository;

class SupabaseUserStatusTest {
    @Test void suspendAndRestoreUseAuthAdminAndPropagateFailures() throws Exception {
        var request = new AtomicReference<String>();
        var profilePatch = new AtomicReference<String>();
        var logoutCall = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/auth/v1/admin/users", exchange -> {
            String path = exchange.getRequestURI().toString();
            String bodyStr = new String(exchange.getRequestBody().readAllBytes(), UTF_8);
            if ("POST".equals(exchange.getRequestMethod()) && path.endsWith("/logout")) {
                logoutCall.set(path);
            } else {
                request.set(exchange.getRequestMethod() + " " + path + " " + bodyStr);
            }
            exchange.sendResponseHeaders(200, -1); exchange.close();
        });
        server.createContext("/rest/v1/profiles", exchange -> {
            profilePatch.set(exchange.getRequestMethod() + " " + exchange.getRequestURI()
                    + " prefer=" + exchange.getRequestHeaders().getFirst("Prefer")
                    + " " + new String(exchange.getRequestBody().readAllBytes(), UTF_8));
            byte[] json = "[{\"id\":\"ok\"}]".getBytes(UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, json.length);
            exchange.getResponseBody().write(json);
            exchange.close();
        });
        server.start();
        try {
            var client = new SupabaseRoleClient("http://127.0.0.1:" + server.getAddress().getPort(), "test-secret", "role");
            UUID user = UUID.randomUUID();
            client.updateUserStatus(user, "SUSPENDED");
            assertThat(request.get()).isEqualTo("PUT /auth/v1/admin/users/" + user
                    + " {\"ban_duration\":\"876000h\",\"app_metadata\":{\"user_status\":\"SUSPENDED\"}}");
            assertThat(profilePatch.get()).isEqualTo("PATCH /rest/v1/profiles?id=eq." + user
                    + " prefer=return=representation {\"status\":\"SUSPENDED\"}");
            assertThat(logoutCall.get()).isEqualTo("/auth/v1/admin/users/" + user + "/logout");
            client.updateUserStatus(user, "ACTIVE");
            assertThat(request.get()).endsWith("{\"ban_duration\":\"none\",\"app_metadata\":{\"user_status\":\"ACTIVE\"}}");
            assertThatThrownBy(() -> client.updateUserStatus(user, "INVALID")).isInstanceOf(DomainException.class);
        } finally { server.stop(0); }

        var listServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        listServer.createContext("/auth/v1/admin/users", exchange -> {
            byte[] json = """
                    {"users":[
                      {"id":"u1","email":"expired@example.com","banned_until":"2020-01-01T00:00:00Z","app_metadata":{"user_status":"ACTIVE"}},
                      {"id":"u2","email":"banned@example.com","banned_until":"2099-01-01T00:00:00Z","app_metadata":{}},
                      {"id":"u3","email":"meta@example.com","banned_until":null,"app_metadata":{"user_status":"SUSPENDED"}}
                    ]}""".getBytes(UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, json.length);
            exchange.getResponseBody().write(json);
            exchange.close();
        });
        listServer.createContext("/rest/v1/user_roles", exchange -> {
            byte[] json = """
                    [
                      {"user_id":"u1","roles":{"code":"ADMIN"}},
                      {"user_id":"u2","roles":{"code":"ORGANIZATION"}}
                    ]""".getBytes(UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, json.length);
            exchange.getResponseBody().write(json);
            exchange.close();
        });
        listServer.start();
        try {
            var client = new SupabaseRoleClient("http://127.0.0.1:" + listServer.getAddress().getPort(), "test-secret", "role");
            var users = client.listUsers();
            assertThat(users).extracting("id", "status", "role")
                    .containsExactly(
                            tuple("u1", "ACTIVE", "ADMIN"),
                            tuple("u2", "SUSPENDED", "ORGANIZATION"),
                            tuple("u3", "SUSPENDED", "CUSTOMER"));
        } finally { listServer.stop(0); }
        var unconfigured = new SupabaseRoleClient("https://placeholder.supabase.co", "placeholder-secret-key", "role");
        assertThatThrownBy(() -> unconfigured.updateUserStatus(UUID.randomUUID(), "SUSPENDED")).isInstanceOf(DomainException.class);
    }

    @Test void adminUserControllerSyncsRedisBlacklistOnSuspendAndRestore() {
        var roleClient = Mockito.mock(SupabaseRoleClient.class);
        var redis = Mockito.mock(StringRedisTemplate.class);
        var ops = (ValueOperations<String, String>)
                Mockito.mock(ValueOperations.class);
        Mockito.when(redis.opsForValue()).thenReturn(ops);
        ObjectProvider<StringRedisTemplate> provider =
                Mockito.mock(ObjectProvider.class);
        Mockito.when(provider.getIfAvailable()).thenReturn(redis);

        var controller = new AdminUserController(
                roleClient, new ServletApiResponseFactory(), provider);
        UUID target = UUID.randomUUID();
        var jwt = Jwt.withTokenValue("tok")
                .header("alg", "none").subject("admin-1").build();
        var req = new MockHttpServletRequest();
        req.setAttribute(CorrelationIdSupport.REQUEST_ATTRIBUTE, "test-trace-id");

        controller.updateStatus(target, new AdminUserController.StatusRequest("SUSPENDED", "Policy violation"), jwt, req);
        Mockito.verify(ops).set("auth:blacklist:user:" + target, "SUSPENDED", Duration.ofHours(24));

        controller.updateStatus(target, new AdminUserController.StatusRequest("ACTIVE"), jwt, req);
        Mockito.verify(redis).delete("auth:blacklist:user:" + target);
    }

    @Test
    void filterSortAndPaginateUsersFindsMatchBeyondPageOneAndExcludesSelf() {
        Instant base = Instant.parse("2026-01-01T00:00:00Z");
        List<OrganizationDtos.AdminUserResponse> all = new ArrayList<>();
        all.add(new OrganizationDtos.AdminUserResponse(
                "admin-self", "Quản Trị Chính", "admin@homecare.vn", "ADMIN", "ACTIVE", base.plusSeconds(100)));
        for (int i = 1; i <= 25; i++) {
            all.add(new OrganizationDtos.AdminUserResponse(
                    "user-" + i,
                    i == 24 ? "Nguyễn Thanh Sơn Target" : "Người Dùng " + i,
                    i == 24 ? "son.target@homecare.vn" : "user" + i + "@homecare.vn",
                    i == 24 ? "TECHNICIAN" : "CUSTOMER",
                    i == 24 ? "SUSPENDED" : "ACTIVE",
                    base.plusSeconds(i)));
        }

        // Page 1 size 10 without filter excludes self -> 25 total users, 3 pages
        var unfiltered = SupabaseRoleClient.filterSortAndPaginateUsers(
                all, 1, 10, null, null, null, "createdAt", "desc", "admin-self");
        assertThat(unfiltered.items()).hasSize(10);
        assertThat(unfiltered.pagination().totalItems()).isEqualTo(25);
        assertThat(unfiltered.pagination().totalPages()).isEqualTo(3);
        assertThat(unfiltered.items()).noneMatch(u -> "admin-self".equals(u.id()));

        // Search + role + status finds record #24 (which would be outside page 1) on page 1
        var filtered = SupabaseRoleClient.filterSortAndPaginateUsers(
                all, 1, 10, "son.target", "TECHNICIAN", "SUSPENDED", "fullName", "asc", "admin-self");
        assertThat(filtered.items()).hasSize(1);
        assertThat(filtered.items().get(0).id()).isEqualTo("user-24");
        assertThat(filtered.pagination().totalItems()).isEqualTo(1);
        assertThat(filtered.pagination().totalPages()).isEqualTo(1);
    }

    @Test
    void suspendUserPersistsOutboxEventWithNonNullRoutingKey() {
        var roleClient = Mockito.mock(SupabaseRoleClient.class);
        var redisProvider = Mockito.mock(ObjectProvider.class);
        var outboxRepo = Mockito.mock(ProviderOutboxEventRepository.class);
        var outboxProvider = Mockito.mock(ObjectProvider.class);
        Mockito.when(outboxProvider.getIfAvailable()).thenReturn(outboxRepo);

        var controller = new AdminUserController(
                roleClient,
                new ServletApiResponseFactory(),
                redisProvider,
                new ProviderAuthProperties(),
                null,
                null,
                outboxProvider,
                null);
        UUID target = UUID.randomUUID();
        var jwt = Jwt.withTokenValue("tok")
                .header("alg", "none").subject("admin-1").build();
        var req = new MockHttpServletRequest();
        req.setAttribute(CorrelationIdSupport.REQUEST_ATTRIBUTE, "test-trace-id");

        var response = controller.updateStatus(
                target,
                new AdminUserController.StatusRequest("SUSPENDED", "Vi phạm"),
                jwt,
                req);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().data().id()).isEqualTo(target);
        assertThat(response.getBody().data().status()).isEqualTo("SUSPENDED");

        var captor = ArgumentCaptor.forClass(ProviderOutboxEventEntity.class);
        Mockito.verify(outboxRepo).save(captor.capture());
        assertThat(captor.getValue().getRoutingKey())
                .isEqualTo(DomainEventContracts.USER_SUSPENDED);
    }

    @Test
    void updateUserStatusSucceedsForManagedAccountWithoutProfileRow() throws Exception {
        var authCalls = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/auth/v1/admin/users", exchange -> {
            authCalls.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.createContext("/rest/v1/profiles", exchange -> {
            byte[] json = "[]".getBytes(UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, json.length);
            exchange.getResponseBody().write(json);
            exchange.close();
        });
        server.start();
        try {
            var client = new SupabaseRoleClient("http://127.0.0.1:" + server.getAddress().getPort(), "test-secret", "role");
            UUID managedUser = UUID.randomUUID();
            assertThatCode(() -> client.updateUserStatus(managedUser, "SUSPENDED")).doesNotThrowAnyException();
            assertThatCode(() -> client.updateUserStatus(managedUser, "ACTIVE")).doesNotThrowAnyException();
            assertThat(authCalls.get()).isEqualTo(3);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void fetchProfilesBatchFallsBackToAuthAdminWhenProfileRowMissing() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/rest/v1/profiles", exchange -> {
            byte[] json = "[{\"id\":\"cust-1\",\"full_name\":\"Khách Hàng A\"}]".getBytes(UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, json.length);
            exchange.getResponseBody().write(json);
            exchange.close();
        });
        server.createContext("/auth/v1/admin/users/tech-1", exchange -> {
            byte[] json = "{\"id\":\"tech-1\",\"email\":\"tech@homecare.vn\",\"user_metadata\":{\"full_name\":\"Nguyễn Văn Kỹ Thuật\"}}".getBytes(UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, json.length);
            exchange.getResponseBody().write(json);
            exchange.close();
        });
        server.start();
        try {
            var client = new SupabaseRoleClient("http://127.0.0.1:" + server.getAddress().getPort(), "test-secret", "role");
            var result = client.fetchProfilesBatch(List.of("cust-1", "tech-1"));
            assertThat(result).containsOnlyKeys("cust-1", "tech-1");
            assertThat(result.get("cust-1").fullName()).isEqualTo("Khách Hàng A");
            assertThat(result.get("tech-1").fullName()).isEqualTo("Nguyễn Văn Kỹ Thuật");
            assertThat(result.get("tech-1").email()).isEqualTo("tech@homecare.vn");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void listUsersIgnoresUserMetadataRoleSpoofingAndMarksManagedWithoutRolesUnassigned() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/auth/v1/admin/users", exchange -> {
            byte[] json = """
                    {"users":[
                      {"id":"spoof-1","email":"spoof@example.com","user_metadata":{"role":"ADMIN"},"app_metadata":{}},
                      {"id":"managed-1","email":"staff@example.com","user_metadata":{"full_name":"Staff One"},"app_metadata":{"account_type":"MANAGED"}}
                    ]}""".getBytes(UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, json.length);
            exchange.getResponseBody().write(json);
            exchange.close();
        });
        server.createContext("/rest/v1/user_roles", exchange -> {
            byte[] json = "[]".getBytes(UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, json.length);
            exchange.getResponseBody().write(json);
            exchange.close();
        });
        server.start();
        try {
            var client = new SupabaseRoleClient("http://127.0.0.1:" + server.getAddress().getPort(), "test-secret", "role");
            var users = client.listUsers();
            assertThat(users).extracting("id", "role")
                    .containsExactly(
                            tuple("spoof-1", "CUSTOMER"),
                            tuple("managed-1", "UNASSIGNED"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void fetchProfilesBatchHandlesPartialAuthAdminFailure() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/rest/v1/profiles", exchange -> {
            byte[] json = "[]".getBytes(UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, json.length);
            exchange.getResponseBody().write(json);
            exchange.close();
        });
        server.createContext("/auth/v1/admin/users/bad-1", exchange -> {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        server.createContext("/auth/v1/admin/users/tech-2", exchange -> {
            byte[] json = "{\"id\":\"tech-2\",\"email\":\"tech2@homecare.vn\",\"user_metadata\":{\"full_name\":\"KTV Hai\"}}".getBytes(UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, json.length);
            exchange.getResponseBody().write(json);
            exchange.close();
        });
        server.start();
        try {
            var client = new SupabaseRoleClient("http://127.0.0.1:" + server.getAddress().getPort(), "test-secret", "role");
            var result = client.fetchProfilesBatch(List.of("bad-1", "tech-2"));
            assertThat(result).containsOnlyKeys("tech-2");
            assertThat(result.get("tech-2").fullName()).isEqualTo("KTV Hai");
            assertThat(result.get("tech-2").email()).isEqualTo("tech2@homecare.vn");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void listUsersClassifiesOrgTechnicianAsTechnicianNotOrganization() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/auth/v1/admin/users", exchange -> {
            byte[] json = """
                    {
                      "users": [
                        {
                          "id": "u-tech",
                          "email": "tech_sg_ac_1@homecare.test",
                          "app_metadata": { "roles": ["TECHNICIAN"] },
                          "user_metadata": { "full_name": "KTV SG_AC_1" }
                        },
                        {
                          "id": "u-org",
                          "email": "demo-owner@homecare.test",
                          "app_metadata": { "roles": ["ORGANIZATION", "PROVIDER"] },
                          "user_metadata": { "full_name": "Chủ Đơn Vị" }
                        }
                      ]
                    }
                    """.getBytes(UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, json.length);
            exchange.getResponseBody().write(json);
            exchange.close();
        });
        server.createContext("/rest/v1/user_roles", exchange -> {
            byte[] json = """
                    [
                      { "user_id": "u-tech", "roles": { "code": "ORGANIZATION" } },
                      { "user_id": "u-org", "roles": { "code": "ORGANIZATION" } }
                    ]
                    """.getBytes(UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, json.length);
            exchange.getResponseBody().write(json);
            exchange.close();
        });
        server.start();
        try {
            var client = new SupabaseRoleClient("http://127.0.0.1:" + server.getAddress().getPort(), "test-secret", "role");
            var users = client.listUsers();
            assertThat(users).hasSize(2);
            var tech = users.stream().filter(u -> u.id().equals("u-tech")).findFirst().orElseThrow();
            var org = users.stream().filter(u -> u.id().equals("u-org")).findFirst().orElseThrow();
            assertThat(tech.role()).isEqualTo("TECHNICIAN");
            assertThat(org.role()).isEqualTo("ORGANIZATION");
        } finally {
            server.stop(0);
        }
    }
}
