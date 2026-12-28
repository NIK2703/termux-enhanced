package com.termux.installer;

import android.content.Context;

import androidx.annotation.NonNull;

import java.io.IOException;
import java.io.InputStream;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * TLS setup for bootstrap downloads. Android 5/6 system trust stores predate
 * the Let's Encrypt ISRG roots used by GitHub, so trust both the platform
 * roots and the bundled ISRG roots.
 */
public final class BootstrapTls {

    private BootstrapTls() {}

    @NonNull
    public static SSLSocketFactory socketFactory(@NonNull Context context) throws IOException {
        try {
            TrustManagerFactory platformFactory = TrustManagerFactory.getInstance(
                TrustManagerFactory.getDefaultAlgorithm());
            platformFactory.init((KeyStore) null);

            KeyStore bundledStore = KeyStore.getInstance(KeyStore.getDefaultType());
            bundledStore.load(null, null);
            CertificateFactory certificateFactory = CertificateFactory.getInstance("X.509");
            loadRoot(context, certificateFactory, bundledStore,
                com.termux.R.raw.isrg_root_x1, "isrg-root-x1");
            loadRoot(context, certificateFactory, bundledStore,
                com.termux.R.raw.isrg_root_x2, "isrg-root-x2");

            TrustManagerFactory bundledFactory = TrustManagerFactory.getInstance(
                TrustManagerFactory.getDefaultAlgorithm());
            bundledFactory.init(bundledStore);

            SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(null, new TrustManager[]{
                new CombinedTrustManager(
                    firstX509(platformFactory.getTrustManagers()),
                    firstX509(bundledFactory.getTrustManagers()))
            }, null);
            return sslContext.getSocketFactory();
        } catch (GeneralSecurityException e) {
            throw new IOException("Failed to initialize TLS trust store", e);
        }
    }

    private static void loadRoot(@NonNull Context context, @NonNull CertificateFactory factory,
                                 @NonNull KeyStore store, int resId, @NonNull String alias)
            throws IOException, GeneralSecurityException {
        try (InputStream in = context.getResources().openRawResource(resId)) {
            Certificate certificate = factory.generateCertificate(in);
            if (!(certificate instanceof X509Certificate)) {
                throw new CertificateException("Not an X.509 certificate: " + alias);
            }
            store.setCertificateEntry(alias, certificate);
        }
    }

    @NonNull
    private static X509TrustManager firstX509(@NonNull TrustManager[] managers)
            throws GeneralSecurityException {
        for (TrustManager manager : managers) {
            if (manager instanceof X509TrustManager) {
                return (X509TrustManager) manager;
            }
        }
        throw new GeneralSecurityException("No X509TrustManager available");
    }

    private static final class CombinedTrustManager implements X509TrustManager {
        private final X509TrustManager mPlatform;
        private final X509TrustManager mBundled;

        CombinedTrustManager(X509TrustManager platform, X509TrustManager bundled) {
            mPlatform = platform;
            mBundled = bundled;
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType)
                throws CertificateException {
            try {
                mPlatform.checkClientTrusted(chain, authType);
            } catch (CertificateException e) {
                mBundled.checkClientTrusted(chain, authType);
            }
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType)
                throws CertificateException {
            try {
                mPlatform.checkServerTrusted(chain, authType);
            } catch (CertificateException platformError) {
                try {
                    mBundled.checkServerTrusted(chain, authType);
                } catch (CertificateException bundledError) {
                    platformError.addSuppressed(bundledError);
                    throw platformError;
                }
            }
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            X509Certificate[] platform = mPlatform.getAcceptedIssuers();
            X509Certificate[] bundled = mBundled.getAcceptedIssuers();
            X509Certificate[] combined = new X509Certificate[platform.length + bundled.length];
            System.arraycopy(platform, 0, combined, 0, platform.length);
            System.arraycopy(bundled, 0, combined, platform.length, bundled.length);
            return combined;
        }
    }
}
