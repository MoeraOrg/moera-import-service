package org.moera.importer.moera;

import java.util.Locale;
import java.util.Optional;
import jakarta.annotation.PostConstruct;
import jakarta.inject.Inject;

import org.moera.importer.model.Destination;
import org.moera.lib.http.OkHttpTransport;
import org.moera.lib.jsonrpc.OkHttpJsonRpcFetcher;
import org.moera.lib.naming.MoeraNaming;
import org.moera.lib.naming.MoeraNamingConnectionException;
import org.moera.lib.node.MoeraNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class MoeraClientFactory {

    private static final String USER_AGENT_FORMAT = "Moera import service/%s";

    @Inject
    private MoeraCarteSourceFactory moeraCarteSourceFactory;

    @Value("${moera.version}")
    private String version;

    @Value("${moera.naming-server:main}")
    private String configuredNamingServer = "main";

    private OkHttpTransport okHttpTransport;
    private OkHttpJsonRpcFetcher okHttpJsonRpcFetcher;

    @PostConstruct
    public void initialize() {
        MoeraNamingServer namingServer;
        try {
            namingServer = MoeraNamingServer.valueOf(configuredNamingServer.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new MoeraConfigurationException("Unsupported Moera naming server", e);
        }
        okHttpTransport = new OkHttpTransport(namingServer == MoeraNamingServer.DEVELOPMENT);
        okHttpJsonRpcFetcher = new OkHttpJsonRpcFetcher(switch (namingServer) {
            case MAIN -> MoeraNaming.MAIN_NAMING_SERVER;
            case DEVELOPMENT -> MoeraNaming.DEV_NAMING_SERVER;
        });
    }

    public MoeraNode create(Destination destination) {
        MoeraNode moeraNode = findPublicNode(destination.nodeName())
            .orElseThrow(() -> new MoeraConfigurationException("Moera node name cannot be resolved"));
        moeraNode.carteSource(moeraCarteSourceFactory.create(destination.nodeName()));
        moeraNode.auth();
        return moeraNode;
    }

    public Optional<MoeraNode> findPublicNode(String nodeName) {
        try {
            String nodeUrl = MoeraNaming.resolve(nodeName, okHttpJsonRpcFetcher);
            if (nodeUrl == null || nodeUrl.isBlank() || nodeUrl.contains("?") || nodeUrl.contains("#")) {
                return Optional.empty();
            }
            MoeraNode moeraNode = new MoeraNode(okHttpTransport, nodeUrl);
            moeraNode.userAgent(USER_AGENT_FORMAT.formatted(version));
            return Optional.of(moeraNode);
        } catch (MoeraNamingConnectionException e) {
            throw new MoeraTemporaryException("Cannot connect to Moera naming service", e);
        } catch (RuntimeException e) {
            throw new MoeraConfigurationException("Cannot resolve Moera node name", e);
        }
    }

}
