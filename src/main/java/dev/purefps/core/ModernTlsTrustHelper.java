package dev.purefps.core;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.Security;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Pont TLS moderne pour Minecraft 1.8.9 (Java 8u51+ -> Java 8u442+) :
 * - Ajoute les autorités racines modernes utilisées par Mojang / Microsoft Azure (DigiCert Global Root G2/G3,
 *   Microsoft RSA Root Certificate Authority 2017) et Let's Encrypt (ISRG Root X1) au TrustManager par défaut,
 *   corrigeant l'erreur trompeuse "The authentication servers are currently down for maintenance" sur les JRE anciens.
 * - Combine le magasin cacerts du JRE, 4 certificats racines publics X.509 embarqués et (sous Windows) WINDOWS-ROOT sans jamais
 *   affaiblir la vérification cryptographique X.509 ni la vérification d'identité d'hôte (X509ExtendedTrustManager).
 * - Active automatiquement TLSv1.2 (et TLSv1.3 si supporté par le JRE) sur toutes les connexions HttpsURLConnection.
 */
public final class ModernTlsTrustHelper {

    public static final String BUNDLED_ROOTS_RESOURCE = "/assets/purefps/certs/modern_roots.crt";

    private static final Object INSTALL_LOCK = new Object();
    private static boolean installAttempted = false;
    private static volatile boolean active = false;

    private ModernTlsTrustHelper() {
    }

    public static boolean installModernRootTrustIfNeeded() {
        if (active) {
            return true;
        }
        synchronized (INSTALL_LOCK) {
            if (installAttempted) {
                return active;
            }
            installAttempted = true;
            return installInternal();
        }
    }

    private static boolean installInternal() {
        try {
            try {
                Security.setProperty("crypto.policy", "unlimited");
            } catch (Exception | LinkageError ignored) {
            }
            try {
                if (System.getProperty("https.protocols") == null) {
                    System.setProperty("https.protocols", "TLSv1.2,TLSv1.3");
                }
                if (System.getProperty("jdk.tls.client.protocols") == null) {
                    System.setProperty("jdk.tls.client.protocols", "TLSv1.2,TLSv1.3");
                }
            } catch (Exception | LinkageError ignored) {
            }

            List<X509TrustManager> delegates = new ArrayList<X509TrustManager>(3);

            try {
                X509TrustManager jvmDefault = buildTrustManagerFromKeyStore(null);
                if (jvmDefault != null
                        && jvmDefault.getAcceptedIssuers() != null
                        && jvmDefault.getAcceptedIssuers().length > 0) {
                    delegates.add(jvmDefault);
                }
            } catch (Exception | LinkageError ignored) {
            }

            X509TrustManager bundled = buildBundledRootsTrustManager();
            if (bundled != null) {
                delegates.add(bundled);
            }

            String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            if (os.contains("win")) {
                try {
                    KeyStore winRoot = KeyStore.getInstance("WINDOWS-ROOT");
                    winRoot.load(null, null);
                    X509TrustManager winTm = buildTrustManagerFromKeyStore(winRoot);
                    if (winTm != null
                            && winTm.getAcceptedIssuers() != null
                            && winTm.getAcceptedIssuers().length > 0) {
                        delegates.add(winTm);
                    }
                } catch (Exception | LinkageError ignored) {
                }
            }

            if (delegates.isEmpty()) {
                return false;
            }

            X509ExtendedTrustManager composite = new CompositeX509TrustManager(delegates);
            SSLContext sslContext = createBestTlsContext();
            sslContext.init(null, new TrustManager[]{composite}, new SecureRandom());

            SSLSocketFactory modernFactory = new ModernProtocolSSLSocketFactory(sslContext.getSocketFactory());
            SSLContext.setDefault(sslContext);
            HttpsURLConnection.setDefaultSSLSocketFactory(modernFactory);
            active = true;
            return true;
        } catch (Exception | LinkageError ignored) {
            return false;
        }
    }

    public static boolean isActive() {
        return active;
    }

    public static List<X509Certificate> loadBundledRootCertificates() throws Exception {
        try (InputStream in = ModernTlsTrustHelper.class.getResourceAsStream(BUNDLED_ROOTS_RESOURCE)) {
            if (in == null) {
                throw new IOException("Missing resource: " + BUNDLED_ROOTS_RESOURCE);
            }
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            Collection<? extends Certificate> certs = cf.generateCertificates(in);
            if (certs == null || certs.isEmpty()) {
                return Collections.emptyList();
            }
            List<X509Certificate> result = new ArrayList<X509Certificate>(certs.size());
            for (Certificate cert : certs) {
                if (cert instanceof X509Certificate) {
                    result.add((X509Certificate) cert);
                }
            }
            return result;
        }
    }

    static X509TrustManager buildBundledRootsTrustManager() {
        try {
            List<X509Certificate> roots = loadBundledRootCertificates();
            if (roots.isEmpty()) {
                return null;
            }
            KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
            ks.load(null, null);
            for (int i = 0; i < roots.size(); i++) {
                ks.setCertificateEntry("mashclient-root-" + i, roots.get(i));
            }
            return buildTrustManagerFromKeyStore(ks);
        } catch (Exception | LinkageError ignored) {
            return null;
        }
    }

    private static X509TrustManager buildTrustManagerFromKeyStore(KeyStore ks) throws Exception {
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        TrustManager[] managers = tmf.getTrustManagers();
        if (managers != null) {
            for (TrustManager manager : managers) {
                if (manager instanceof X509TrustManager) {
                    return (X509TrustManager) manager;
                }
            }
        }
        return null;
    }

    private static SSLContext createBestTlsContext() throws Exception {
        try {
            return SSLContext.getInstance("TLSv1.3");
        } catch (Exception | LinkageError ignored) {
        }
        try {
            return SSLContext.getInstance("TLSv1.2");
        } catch (Exception | LinkageError ignored) {
            return SSLContext.getInstance("TLS");
        }
    }

    static final class CompositeX509TrustManager extends X509ExtendedTrustManager {
        @FunctionalInterface
        private interface DelegateCheck {
            void verify(X509TrustManager tm) throws CertificateException;
        }

        private static final String UNTRUSTED_CLIENT = "Untrusted client certificate chain";
        private static final String UNTRUSTED_SERVER = "Untrusted server certificate chain";

        private final X509TrustManager[] delegates;
        private final X509Certificate[] acceptedIssuers;

        CompositeX509TrustManager(List<X509TrustManager> managers) {
            List<X509TrustManager> cleanDelegates = new ArrayList<X509TrustManager>();
            Set<X509Certificate> merged = new LinkedHashSet<X509Certificate>();
            if (managers != null) {
                for (X509TrustManager delegate : managers) {
                    if (delegate == null) {
                        continue;
                    }
                    cleanDelegates.add(delegate);
                    X509Certificate[] issuers = delegate.getAcceptedIssuers();
                    if (issuers != null) {
                        for (X509Certificate issuer : issuers) {
                            if (issuer != null) {
                                merged.add(issuer);
                            }
                        }
                    }
                }
            }
            this.delegates = cleanDelegates.toArray(new X509TrustManager[0]);
            this.acceptedIssuers = merged.toArray(new X509Certificate[0]);
        }

        private void verifyWithDelegates(X509Certificate[] chain, String fallbackError, DelegateCheck check)
                throws CertificateException {
            if (chain == null || chain.length == 0) {
                throw new CertificateException("Empty X.509 certificate chain");
            }
            CertificateException firstError = null;
            for (X509TrustManager tm : this.delegates) {
                try {
                    check.verify(tm);
                    return;
                } catch (CertificateException ex) {
                    if (firstError == null) {
                        firstError = ex;
                    }
                } catch (RuntimeException rex) {
                    if (firstError == null) {
                        firstError = new CertificateException(rex.getMessage(), rex);
                    }
                }
            }
            throw firstError != null ? firstError : new CertificateException(fallbackError);
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            verifyWithDelegates(chain, UNTRUSTED_CLIENT, tm -> tm.checkClientTrusted(chain, authType));
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
            verifyWithDelegates(chain, UNTRUSTED_CLIENT, tm -> {
                if (tm instanceof X509ExtendedTrustManager) {
                    ((X509ExtendedTrustManager) tm).checkClientTrusted(chain, authType, socket);
                } else {
                    tm.checkClientTrusted(chain, authType);
                }
            });
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
            verifyWithDelegates(chain, UNTRUSTED_CLIENT, tm -> {
                if (tm instanceof X509ExtendedTrustManager) {
                    ((X509ExtendedTrustManager) tm).checkClientTrusted(chain, authType, engine);
                } else {
                    tm.checkClientTrusted(chain, authType);
                }
            });
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            verifyWithDelegates(chain, UNTRUSTED_SERVER, tm -> tm.checkServerTrusted(chain, authType));
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
            verifyWithDelegates(chain, UNTRUSTED_SERVER, tm -> {
                if (tm instanceof X509ExtendedTrustManager) {
                    ((X509ExtendedTrustManager) tm).checkServerTrusted(chain, authType, socket);
                } else {
                    tm.checkServerTrusted(chain, authType);
                }
            });
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
            verifyWithDelegates(chain, UNTRUSTED_SERVER, tm -> {
                if (tm instanceof X509ExtendedTrustManager) {
                    ((X509ExtendedTrustManager) tm).checkServerTrusted(chain, authType, engine);
                } else {
                    tm.checkServerTrusted(chain, authType);
                }
            });
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return this.acceptedIssuers.clone();
        }
    }

    private static final class ModernProtocolSSLSocketFactory extends SSLSocketFactory {
        private static final String[] PROTO_13 = {"TLSv1.3"};
        private static final String[] PROTO_12 = {"TLSv1.2"};
        private static final String[] PROTO_13_12 = {"TLSv1.3", "TLSv1.2"};
        private static final String[] PROTO_12_13 = {"TLSv1.2", "TLSv1.3"};

        private final SSLSocketFactory delegate;

        ModernProtocolSSLSocketFactory(SSLSocketFactory delegate) {
            this.delegate = Objects.requireNonNull(delegate, "delegate");
        }

        private static Socket enableModernTls(Socket socket) {
            if (socket instanceof SSLSocket) {
                SSLSocket ssl = (SSLSocket) socket;
                String[] supported = ssl.getSupportedProtocols();
                if (supported != null) {
                    int idx13 = -1;
                    int idx12 = -1;
                    for (int i = 0; i < supported.length; i++) {
                        String p = supported[i];
                        if ("TLSv1.3".equals(p)) {
                            idx13 = i;
                        } else if ("TLSv1.2".equals(p)) {
                            idx12 = i;
                        }
                    }
                    try {
                        if (idx13 >= 0 && idx12 >= 0) {
                            ssl.setEnabledProtocols((idx13 < idx12 ? PROTO_13_12 : PROTO_12_13).clone());
                        } else if (idx13 >= 0) {
                            ssl.setEnabledProtocols(PROTO_13.clone());
                        } else if (idx12 >= 0) {
                            ssl.setEnabledProtocols(PROTO_12.clone());
                        }
                    } catch (IllegalArgumentException ignored) {
                    }
                }
            }
            return socket;
        }

        @Override
        public String[] getDefaultCipherSuites() {
            return this.delegate.getDefaultCipherSuites();
        }

        @Override
        public String[] getSupportedCipherSuites() {
            return this.delegate.getSupportedCipherSuites();
        }

        @Override
        public Socket createSocket(Socket s, String host, int port, boolean autoClose) throws IOException {
            return enableModernTls(this.delegate.createSocket(s, host, port, autoClose));
        }

        @Override
        public Socket createSocket(String host, int port) throws IOException {
            return enableModernTls(this.delegate.createSocket(host, port));
        }

        @Override
        public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
            return enableModernTls(this.delegate.createSocket(host, port, localHost, localPort));
        }

        @Override
        public Socket createSocket(InetAddress host, int port) throws IOException {
            return enableModernTls(this.delegate.createSocket(host, port));
        }

        @Override
        public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException {
            return enableModernTls(this.delegate.createSocket(address, port, localAddress, localPort));
        }

        @Override
        public Socket createSocket() throws IOException {
            return enableModernTls(this.delegate.createSocket());
        }
    }
}
