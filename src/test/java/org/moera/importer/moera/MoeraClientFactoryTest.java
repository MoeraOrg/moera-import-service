package org.moera.importer.moera;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.moera.importer.model.Destination;
import org.moera.importer.config.MoeraAuthenticationProperties;
import org.moera.lib.http.RejectedHttpTargetException;
import org.moera.lib.jsonrpc.JsonRpcRequest;
import org.moera.lib.jsonrpc.JsonRpcResponse;
import org.moera.lib.jsonrpc.OkHttpJsonRpcFetcher;
import org.moera.lib.naming.MoeraNaming;
import org.moera.lib.node.MoeraNode;
import org.moera.lib.node.NodeAuth;
import org.moera.lib.node.carte.CarteSource;
import org.moera.lib.node.types.body.LinkPreview;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.when;

class MoeraClientFactoryTest {

    @ParameterizedTest
    @ValueSource(strings = {
        "https://invalid host.example", "http://127.0.0.1", "http://[::1]", "http://localhost", "http://[fd00::1]",
        "https://node.example/?query", "https://node.example/#fragment", "https://user@node.example",
        "http://999.999.999.999"
    })
    void keepsSourcePreviewWhenRegisteredNodeHasNoPublicEndpoint(String nodeUri) {
        MoeraService service = new MoeraService();
        ReflectionTestUtils.setField(service, "moeraClientFactory", factory(mock(MoeraCarteSourceFactory.class)));
        try (MockedStatic<MoeraNaming> naming = mockStatic(MoeraNaming.class)) {
            naming.when(() -> MoeraNaming.resolve(any(), any())).thenReturn(nodeUri);

            LinkPreview preview = service.getPostingPreview("https://moera.page/@alice/~/post/123");

            assertThat(preview).isNull();
        }
    }

    @Test
    void readsPublicPostingAtLocalNodeWithDevelopmentNaming() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/moera/api/postings/local-post", exchange -> {
            try (exchange) {
                if (exchange.getRequestHeaders().containsKey("Authorization")) {
                    exchange.sendResponseHeaders(403, -1);
                    return;
                }
                byte[] json = "{\"ownerName\":\"author_0\",\"heading\":\"Local heading\"}"
                    .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, json.length);
                exchange.getResponseBody().write(json);
            }
        });
        server.start();
        try (MockedStatic<MoeraNaming> naming = mockStatic(MoeraNaming.class)) {
            naming.when(() -> MoeraNaming.resolve(any(), any()))
                .thenReturn("http://127.0.0.1:" + server.getAddress().getPort());
            MoeraService service = new MoeraService();
            ReflectionTestUtils.setField(service, "moeraClientFactory", factory(mock(MoeraCarteSourceFactory.class),
                "development"));

            LinkPreview preview = service.getPostingPreview("https://moera.page/@alice/~/post/local-post");

            assertThat(preview.getDescription()).isEqualTo("Local heading");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void allowsDeliveryToLocalNodesOnlyWithDevelopmentNaming() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicReference<String> authorization = new AtomicReference<>();
        server.createContext("/moera/api/features", exchange -> {
            try (exchange) {
                authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                byte[] json = "{}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, json.length);
                exchange.getResponseBody().write(json);
            }
        });
        server.start();
        try (MockedStatic<MoeraNaming> naming = mockStatic(MoeraNaming.class)) {
            naming.when(() -> MoeraNaming.resolve(any(), any()))
                .thenReturn("http://127.0.0.1:" + server.getAddress().getPort());
            MoeraCarteSourceFactory cartes = mock(MoeraCarteSourceFactory.class);
            when(cartes.create("alice")).thenReturn(() -> "test-carte");

            var main = factory(cartes).create(destination());
            assertThatThrownBy(main::getFeatures).hasCauseInstanceOf(RejectedHttpTargetException.class);
            assertThat(authorization.get()).isNull();

            var development = factory(cartes, "development").create(destination());
            assertThat(development.getFeatures()).isNotNull();
            assertThat(authorization.get()).isEqualTo("Bearer carte:test-carte");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void reusesNodeTransportAcrossClients() {
        MoeraCarteSourceFactory moeraCarteSourceFactory = mock(MoeraCarteSourceFactory.class);
        when(moeraCarteSourceFactory.create("alice")).thenReturn(() -> "signed-carte");
        MoeraClientFactory factory = factory(moeraCarteSourceFactory);

        try (MockedStatic<MoeraNaming> naming = mockStatic(MoeraNaming.class)) {
            naming.when(() -> MoeraNaming.resolve(any(), any())).thenReturn("https://node.example");

            MoeraNode first = factory.create(destination());
            MoeraNode second = factory.create(destination());
            MoeraNode anonymous = factory.findPublicNode("alice").orElseThrow();

            assertThat(ReflectionTestUtils.getField(first, "transport"))
                .isSameAs(ReflectionTestUtils.getField(second, "transport"))
                .isSameAs(ReflectionTestUtils.getField(anonymous, "transport"));
        }
    }

    @Test
    void reusesNamingFetcherAcrossResolutions() {
        MoeraCarteSourceFactory moeraCarteSourceFactory = mock(MoeraCarteSourceFactory.class);
        when(moeraCarteSourceFactory.create("alice")).thenReturn(() -> "signed-carte");
        MoeraClientFactory factory = factory(moeraCarteSourceFactory);
        List<Function<JsonRpcRequest, JsonRpcResponse>> fetchers = new ArrayList<>();

        try (MockedStatic<MoeraNaming> naming = mockStatic(MoeraNaming.class)) {
            naming.when(() -> MoeraNaming.resolve(any(), any())).thenAnswer(invocation -> {
                fetchers.add(invocation.getArgument(1));
                return "https://node.example";
            });

            factory.create(destination());
            factory.create(destination());

            assertThat(fetchers).hasSize(2);
            assertThat(fetchers.get(0)).isSameAs(fetchers.get(1));
        }
    }

    @Test
    void resolvesNodeEveryTimeAndCreatesAuthenticatedClient() {
        MoeraCarteSourceFactory moeraCarteSourceFactory = mock(MoeraCarteSourceFactory.class);
        CarteSource carteSource = () -> "signed-carte";
        when(moeraCarteSourceFactory.create("alice")).thenReturn(carteSource);
        MoeraClientFactory factory = factory(moeraCarteSourceFactory);
        Instant now = Instant.parse("2026-08-27T12:00:00Z");
        Destination destination = new Destination(1, "alice", now, now);

        try (MockedStatic<MoeraNaming> naming = mockStatic(MoeraNaming.class)) {
            naming.when(() -> MoeraNaming.resolve(any(), any()))
                .thenReturn("https://first.example", "https://second.example");

            MoeraNode first = factory.create(destination);
            MoeraNode second = factory.create(destination);

            assertThat(first.getRoot()).isEqualTo("https://first.example/moera");
            assertThat(second.getRoot()).isEqualTo("https://second.example/moera");
            assertThat(ReflectionTestUtils.getField(first, "token")).isNull();
            assertThat(ReflectionTestUtils.getField(first, "carteSource")).isSameAs(carteSource);
            assertThat(ReflectionTestUtils.getField(first, "authMethod")).isEqualTo(NodeAuth.PEER);
            naming.verify(() -> MoeraNaming.resolve(any(), any()), times(2));
        }
    }

    @Test
    void createsClientWithVersionedUserAgent() {
        MoeraCarteSourceFactory moeraCarteSourceFactory = mock(MoeraCarteSourceFactory.class);
        when(moeraCarteSourceFactory.create("alice")).thenReturn(() -> "signed-carte");
        ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withPropertyValues("moera.version=0.1.0")
            .withBean(Clock.class, Clock::systemUTC)
            .withBean(MoeraAuthenticationProperties.class, () -> mock(MoeraAuthenticationProperties.class))
            .withBean(MoeraCarteSourceFactory.class, () -> moeraCarteSourceFactory)
            .withBean(MoeraClientFactory.class);

        try (MockedStatic<MoeraNaming> naming = mockStatic(MoeraNaming.class)) {
            naming.when(() -> MoeraNaming.resolve(any(), any())).thenReturn("https://node.example");

            contextRunner.run(context -> {
                MoeraNode client = context.getBean(MoeraClientFactory.class).create(destination());

                assertThat(ReflectionTestUtils.getField(client, "userAgent"))
                    .isEqualTo("Moera import service/0.1.0");
            });
        }
    }

    @Test
    void resolvesNodeThroughDevelopmentNamingServerWhenConfigured() {
        MoeraCarteSourceFactory moeraCarteSourceFactory = mock(MoeraCarteSourceFactory.class);
        when(moeraCarteSourceFactory.create("alice")).thenReturn(() -> "signed-carte");
        AtomicReference<Function<JsonRpcRequest, JsonRpcResponse>> fetcher = new AtomicReference<>();
        ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withPropertyValues("moera.naming-server=development")
            .withBean(Clock.class, Clock::systemUTC)
            .withBean(MoeraAuthenticationProperties.class, () -> mock(MoeraAuthenticationProperties.class))
            .withBean(MoeraCarteSourceFactory.class, () -> moeraCarteSourceFactory)
            .withBean(MoeraClientFactory.class);

        try (MockedStatic<MoeraNaming> naming = mockStatic(MoeraNaming.class)) {
            naming.when(() -> MoeraNaming.resolve(any(), any())).thenAnswer(invocation -> {
                fetcher.set(invocation.getArgument(1));
                return "https://node.example";
            });

            contextRunner.run(context -> context.getBean(MoeraClientFactory.class).create(destination()));

            assertThat(fetcher.get()).isInstanceOf(OkHttpJsonRpcFetcher.class);
            assertThat(ReflectionTestUtils.getField(fetcher.get(), "url"))
                .isEqualTo(MoeraNaming.DEV_NAMING_SERVER);
        }
    }

    @Test
    void rejectsUnknownNamingServerAtStartup() {
        MoeraCarteSourceFactory moeraCarteSourceFactory = mock(MoeraCarteSourceFactory.class);
        ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withPropertyValues("moera.naming-server=private")
            .withBean(Clock.class, Clock::systemUTC)
            .withBean(MoeraAuthenticationProperties.class, () -> mock(MoeraAuthenticationProperties.class))
            .withBean(MoeraCarteSourceFactory.class, () -> moeraCarteSourceFactory)
            .withBean(MoeraClientFactory.class);

        contextRunner.run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasCauseInstanceOf(MoeraConfigurationException.class);
        });
    }

    private Destination destination() {
        Instant now = Instant.parse("2026-08-27T12:00:00Z");
        return new Destination(1, "alice", now, now);
    }

    private MoeraClientFactory factory(MoeraCarteSourceFactory moeraCarteSourceFactory) {
        return factory(moeraCarteSourceFactory, "main");
    }

    private MoeraClientFactory factory(MoeraCarteSourceFactory moeraCarteSourceFactory, String namingServer) {
        MoeraClientFactory factory = new MoeraClientFactory();
        ReflectionTestUtils.setField(factory, "moeraCarteSourceFactory", moeraCarteSourceFactory);
        ReflectionTestUtils.setField(factory, "configuredNamingServer", namingServer);
        factory.initialize();
        return factory;
    }

}
