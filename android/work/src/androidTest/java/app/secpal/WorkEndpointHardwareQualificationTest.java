// SPDX-FileCopyrightText: 2026 SecPal Contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package app.secpal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.os.Build;
import android.os.Bundle;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.spec.ECGenParameterSpec;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;

/** Opt-in exchange with an independently controlled offline qualification verifier. */
@RunWith(AndroidJUnit4.class)
public final class WorkEndpointHardwareQualificationTest {

    private static final int EVIDENCE_AVAILABLE = 2;
    private static final String STORE = "AndroidKeyStore";
    private static final String PREFIX = "secpal-work-qualification-v1-";
    private static final byte[] PROOF_DOMAIN =
        "SecPal work endpoint proof v1\0".getBytes(StandardCharsets.US_ASCII);
    private static final int BASE64_FLAGS =
        Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP;

    @Test
    public void exchangeWithQualificationVerifier() throws Exception {
        Bundle arguments = InstrumentationRegistry.getArguments();
        String action = arguments.getString("secpalWorkQualification");
        assumeTrue("Physical Work endpoint qualification is opt-in", action != null);

        assertEquals("Unexpected target application", "io.secpal",
            InstrumentationRegistry.getInstrumentation().getTargetContext().getPackageName());
        String enrollment = arguments.getString("secpalWorkEnrollmentNonce");
        byte[] attestationChallenge = nonce(enrollment);
        String alias = PREFIX + enrollment;
        KeyStore store = KeyStore.getInstance(STORE);
        store.load(null);

        switch (action) {
            case "enroll":
                publish(enroll(store, alias, attestationChallenge));
                break;
            case "prove":
                String proof = arguments.getString("secpalWorkProofNonce");
                assertNotEquals("Enrollment and proof use independent challenges", enrollment, proof);
                publish(prove(store, alias, nonce(proof)));
                break;
            case "discard":
                store.deleteEntry(alias);
                assertFalse("Qualification key still present", store.containsAlias(alias));
                break;
            default:
                throw new IllegalArgumentException("Invalid Work qualification action");
        }
    }

    private static JSONObject enroll(KeyStore store, String alias, byte[] challenge)
        throws Exception {
        assertTrue("Enrollment challenge was already used", !store.containsAlias(alias));
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            throw new IllegalStateException("Work qualification requires Android 12 or later");
        }

        KeyPairGenerator generator = KeyPairGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_EC,
            STORE
        );
        generator.initialize(
            new KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setAttestationChallenge(challenge)
                .setDevicePropertiesAttestationIncluded(true)
                .build()
        );
        generator.generateKeyPair();
        boolean exportedAttestation = false;
        try {
            readNonExportableKey(store, alias);
            Certificate[] chain = store.getCertificateChain(alias);
            assertNotNull("Missing Android attestation chain", chain);
            assertTrue("Missing attestation issuer", chain.length >= 2);

            JSONArray certificates = new JSONArray();
            for (Certificate certificate : chain) {
                certificates.put(encode(certificate.getEncoded()));
            }
            JSONObject evidence = new JSONObject()
                .put("version", 1)
                .put("attestation_chain", certificates);
            exportedAttestation = true;
            return evidence;
        } finally {
            if (!exportedAttestation) {
                store.deleteEntry(alias);
            }
        }
    }

    private static JSONObject prove(KeyStore store, String alias, byte[] challenge)
        throws Exception {
        Signature signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(readNonExportableKey(store, alias));
        signer.update(PROOF_DOMAIN);
        signer.update(challenge);

        return new JSONObject().put("version", 1).put("signature_der", encode(signer.sign()));
    }

    private static PrivateKey readNonExportableKey(KeyStore store, String alias)
        throws Exception {
        PrivateKey key = (PrivateKey) store.getKey(alias, null);
        assertNotNull("Qualification key unavailable", key);
        assertNull("Qualification key unexpectedly has an export encoding", key.getFormat());
        return key;
    }

    private static byte[] nonce(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_-]{43}")) {
            throw new IllegalArgumentException("Invalid Work qualification nonce");
        }
        byte[] decoded = Base64.decode(value, BASE64_FLAGS);
        if (decoded.length != 32 || !encode(decoded).equals(value)) {
            throw new IllegalArgumentException("Invalid Work qualification nonce");
        }
        return decoded;
    }

    private static String encode(byte[] bytes) {
        return Base64.encodeToString(bytes, BASE64_FLAGS);
    }

    private static void publish(JSONObject document) {
        Bundle result = new Bundle();
        result.putString("secpalWorkQualificationResult", document.toString());
        InstrumentationRegistry.getInstrumentation().sendStatus(EVIDENCE_AVAILABLE, result);
    }
}
