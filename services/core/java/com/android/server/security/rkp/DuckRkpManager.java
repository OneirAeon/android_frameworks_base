/* SPDX-License-Identifier: Apache-2.0 */
package com.android.server.security.rkp;

import android.os.Binder;
import android.os.Bundle;
import android.os.Process;
import android.os.SystemClock;
import android.os.UserHandle;
import android.security.trickystore.KeyBoxManager;
import android.util.Slog;

import com.android.server.spoof.AttestationConfigService;

import java.nio.charset.StandardCharsets;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Generates a device keybox through the IRPC HAL and the RKP v1 protocol, storing the
 * result in the per-user attestation configuration. Privileged operations are limited
 * to the system Settings UID, matching AttestationConfigService.
 */
public final class DuckRkpManager {
    private static final String TAG = "DuckRkp";
    private static final long TIMEOUT_MS = 90000;
    private static final long COOLDOWN_MS = 60000;

    private final AttestationConfigService mConfig;
    private final ExecutorService mWorker = Executors.newSingleThreadExecutor(
            runnable -> new Thread(runnable, "DuckRkp"));
    private long mStartedAt;
    private long mLastAttempt = -COOLDOWN_MS;
    private boolean mBusy;
    private String mStage = "idle";
    private String mFailure = "";
    private int mDetail;

    public DuckRkpManager(AttestationConfigService config) {
        mConfig = config;
    }

    /** Privileged metadata view for the Settings UI; never contains key material. */
    public synchronized Bundle getState() {
        requireManager();
        Bundle state = new Bundle();
        boolean enabled = mConfig.getDuckRkpEnabled();
        long expiresAt = mConfig.getDuckKeyboxExpiry();
        state.putBoolean("available", hardwareAvailable());
        state.putBoolean("enabled", enabled);
        state.putBoolean("busy", mBusy);
        state.putBoolean("has_keybox", mConfig.hasDuckKeybox());
        state.putBoolean("active", enabled && mConfig.hasDuckKeybox()
                && expiresAt > System.currentTimeMillis());
        state.putLong("expires_at", expiresAt);
        state.putLong("retry_after_ms", Math.max(0,
                COOLDOWN_MS - (SystemClock.elapsedRealtime() - mLastAttempt)));
        state.putString("stage", mStage);
        state.putString("error", mBusy && SystemClock.elapsedRealtime() - mStartedAt >= TIMEOUT_MS
                ? "timeout" : mFailure);
        state.putInt("detail", mDetail);
        return state;
    }

    public synchronized void setEnabled(boolean enabled) {
        requireManager();
        mConfig.setDuckRkpEnabled(enabled);
        mFailure = "";
        mStage = "idle";
    }

    public synchronized void provision() {
        requireManager();
        if (!mConfig.getDuckRkpEnabled()) {
            throw new IllegalStateException("Device RKP is disabled");
        }
        long now = SystemClock.elapsedRealtime();
        if (mBusy || now - mLastAttempt < COOLDOWN_MS) {
            throw new IllegalStateException("An RKP request is active or was attempted recently");
        }
        mStartedAt = now;
        mLastAttempt = now;
        mBusy = true;
        mFailure = "";
        mDetail = 0;
        mStage = "hardware";
        mWorker.execute(this::runProvisioning);
    }

    private void runProvisioning() {
        try {
            DuckRkpCertificates.Result result = DuckRkpV1.provision(stage -> progress(stage));
            progress("saving");
            validateGenerated(result.xml);
            // A disable during the network round trip must not leave a saved keybox.
            if (!mConfig.getDuckRkpEnabled()) {
                synchronized (this) {
                    mStage = "idle";
                    mFailure = "canceled";
                }
                return;
            }
            mConfig.saveDuckKeybox(result.xml, result.expiresAt);
            mStage = "ready";
        } catch (Exception e) {
            synchronized (this) {
                if (e instanceof DuckRkpV1.Failure) {
                    mFailure = ((DuckRkpV1.Failure) e).code;
                    mDetail = ((DuckRkpV1.Failure) e).detail;
                } else {
                    mFailure = "provision_failed";
                }
                mStage = "idle";
                Slog.w(TAG, "Provisioning ended: " + mFailure + " (" + mDetail + ")");
            }
        } finally {
            synchronized (this) {
                mBusy = false;
            }
        }
    }

    private synchronized void progress(String stage) throws DuckRkpV1.Failure {
        if (SystemClock.elapsedRealtime() - mStartedAt >= TIMEOUT_MS) {
            throw new DuckRkpV1.Failure("timeout");
        }
        mStage = stage;
    }

    /**
     * Validates the generated document before it reaches the configuration file: the
     * parser must accept it, the private key must match its certificate and the chain
     * must pass the attestation-root checks in DuckRkpCertificates.
     */
    private static long validateGenerated(String xml) throws Exception {
        KeyBoxManager manager = new KeyBoxManager();
        if (!manager.parseKeybox(xml)) throw new IllegalArgumentException("Invalid keybox");
        KeyBoxManager.KeyBox keybox = manager.getKeybox("EC");
        if (keybox == null) throw new IllegalArgumentException("Missing EC signing key");
        Signature proof = Signature.getInstance("SHA256withECDSA");
        byte[] challenge = "TrickyStore key match".getBytes(StandardCharsets.UTF_8);
        proof.initSign(keybox.keyPair.getPrivate());
        proof.update(challenge);
        byte[] signature = proof.sign();
        proof.initVerify(keybox.keyPair.getPublic());
        proof.update(challenge);
        if (!proof.verify(signature)) throw new IllegalArgumentException("Key mismatch");
        List<X509Certificate> certificates = new ArrayList<>();
        for (Certificate certificate : keybox.certificates) {
            certificates.add((X509Certificate) certificate);
        }
        for (int i = 0; i + 1 < certificates.size(); i++) {
            X509Certificate child = certificates.get(i);
            X509Certificate issuer = certificates.get(i + 1);
            if (!child.getIssuerX500Principal().equals(issuer.getSubjectX500Principal())) {
                throw new IllegalArgumentException("Certificate issuer mismatch");
            }
            child.verify(issuer.getPublicKey());
        }
        return DuckRkpCertificates.validate(certificates);
    }

    private static void requireManager() {
        int uid = Binder.getCallingUid();
        if (UserHandle.getAppId(uid) != Process.SYSTEM_UID) {
            throw new SecurityException("Only the system Settings UID may manage device RKP");
        }
    }

    /** IRPC availability without leaking hardware details into the state Bundle. */
    private static boolean hardwareAvailable() {
        return android.os.ServiceManager.isDeclared(DuckRkpV1.SERVICE);
    }
}