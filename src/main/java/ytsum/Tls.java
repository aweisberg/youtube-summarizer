/*
 * Copyright 2026 Ariel Weisberg
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ytsum;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.Collections;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManagerFactory;

/**
 * The login. The server proves itself with its own certificate and accepts only a client that proves
 * itself with a certificate issued by the one private authority in {@code ca}. That happens in the TLS
 * handshake, before a single byte of a request is read, so a stranger on the internet reaches the JDK's
 * TLS code and nothing of this program.
 */
public final class Tls {
    private Tls() {}

    public static SSLContext context(Path keystore, Path keystorePasswordFile, Path ca)
            throws IOException, GeneralSecurityException {
        char[] password = Files.readString(keystorePasswordFile).strip().toCharArray();
        KeyStore own = load(keystore, password);
        KeyManagerFactory keys = KeyManagerFactory.getInstance("PKIX");
        keys.init(own, password);

        KeyStore trusted = KeyStore.getInstance("PKCS12");
        trusted.load(null, null);
        try (InputStream in = Files.newInputStream(ca)) {
            trusted.setCertificateEntry("ca", CertificateFactory.getInstance("X.509").generateCertificate(in));
        }
        TrustManagerFactory trust = TrustManagerFactory.getInstance("PKIX");
        trust.init(trusted);

        SSLContext context = SSLContext.getInstance("TLSv1.3");
        context.init(keys.getKeyManagers(), trust.getTrustManagers(), null);
        return context;
    }

    /**
     * When the certificate in a keystore ends. A server's cannot run longer than 825 days for Apple's
     * platforms to accept it, and once it has ended the browser refuses the site outright, so the page
     * has to say so beforehand.
     */
    public static Instant certificateEnds(Path keystore, Path keystorePasswordFile)
            throws IOException, GeneralSecurityException {
        KeyStore own = load(keystore, Files.readString(keystorePasswordFile).strip().toCharArray());
        for (String alias : Collections.list(own.aliases())) {
            if (own.isKeyEntry(alias) && own.getCertificate(alias) instanceof X509Certificate certificate) {
                return certificate.getNotAfter().toInstant();
            }
        }
        throw new GeneralSecurityException(keystore + " holds no certificate with a key");
    }

    private static KeyStore load(Path keystore, char[] password) throws IOException, GeneralSecurityException {
        KeyStore own = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(keystore)) {
            own.load(in, password);
        }
        return own;
    }

    /** TLS 1.3 and nothing older; no client certificate, no connection. */
    public static SSLParameters parameters(SSLContext context) {
        SSLParameters parameters = context.getDefaultSSLParameters();
        parameters.setProtocols(new String[] {"TLSv1.3"});
        parameters.setNeedClientAuth(true);
        return parameters;
    }
}
