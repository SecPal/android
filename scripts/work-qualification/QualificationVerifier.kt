// SPDX-FileCopyrightText: 2026 SecPal Contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package app.secpal.qualification

import com.android.keyattestation.verifier.*
import com.android.keyattestation.verifier.challengecheckers.ChallengeMatcher
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.protobuf.ByteString
import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.Path
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.time.Instant
import java.util.Base64
import java.util.HexFormat
import kotlin.system.exitProcess

private val gson = Gson()
private val decoder = Base64.getUrlDecoder()
private val encoder = Base64.getUrlEncoder().withoutPadding()

private class Denial(val reason: String) : Exception()

private fun ensure(allowed: Boolean, reason: String) {
    if (!allowed) throw Denial(reason)
}

private fun verify(
    certificateBytes: List<ByteArray>,
    nonce: ByteArray,
    signer: ByteArray,
    version: Long,
    model: String,
    denied: Set<String>,
): Map<String, Any> {
    ensure(certificateBytes.size in 2..8, "chain_length")
    val factory = CertificateFactory.getInstance("X.509")
    val chain = certificateBytes.map {
        ensure(it.size in 1..8192, "certificate_length")
        ByteArrayInputStream(it).use { stream ->
            val certificate = factory.generateCertificate(stream) as X509Certificate
            ensure(stream.available() == 0 && certificate.encoded.contentEquals(it), "certificate_der")
            certificate
        }
    }
    val expectedApplication = AttestationApplicationId(
        setOf(AttestationPackageInfo("io.secpal", BigInteger.valueOf(version))),
        setOf(ByteString.copyFrom(signer)),
    )
    ensure(chain.none { it.serialNumber.toString(16) in denied }, "certificate_status")
    val anchors = GoogleTrustAnchors().filterNot {
        it.trustedCert.serialNumber.toString(16) in denied
    }.toSet()
    ensure(anchors.isNotEmpty(), "trust_anchors")
    var description: KeyDescription? = null
    val verifier = Verifier(
        { anchors },
        { denied },
        { Instant.now() },
        expectedApplication,
        constraintConfig {
            attestationApplicationId { AttestationApplicationIdConstraint.STRICT }
            additionalConstraint { SecurityLevelConstraint.MATCHES_CERTIFICATE }
        },
    )
    val result = verifier.verify(
        chain,
        ChallengeMatcher(ByteString.copyFrom(nonce)),
        log = object : LogHook {
            override fun createRequestLog() = object : VerifyRequestLog {
                override fun logKeyDescription(keyDescription: KeyDescription) {
                    description = keyDescription
                }
            }
        },
    )
    if (result !is VerificationResult.Success) {
        throw Denial(result::class.simpleName ?: "attestation")
    }
    ensure(result.deviceLocked && result.verifiedBootState == VerifiedBootState.VERIFIED, "verified_boot")
    ensure(result.securityLevel in setOf(SecurityLevel.TRUSTED_ENVIRONMENT, SecurityLevel.STRONG_BOX), "hardware")
    val verified = description ?: throw Denial("description")
    val hardware = verified.hardwareEnforced
    ensure(verified.uniqueId.isEmpty && hardware.attestationIdSerial == null &&
        hardware.attestationIdImei == null && hardware.attestationIdSecondImei == null &&
        hardware.attestationIdMeid == null, "unexpected_device_identifier")
    ensure(verified.softwareEnforced.attestationApplicationId == expectedApplication, "exact_application")
    // KeyMint values for EC, P-256, SIGN and SHA-256 from the attestation schema.
    ensure(hardware.algorithms == BigInteger.valueOf(3) && hardware.keySize == BigInteger.valueOf(256) &&
        hardware.ecCurve == BigInteger.ONE && hardware.purposes == setOf(BigInteger.TWO) &&
        hardware.digests == setOf(BigInteger.valueOf(4)), "key_parameters")
    val publicKey = result.publicKey as? ECPublicKey ?: throw Denial("public_key")
    ensure(publicKey.params.curve.field.fieldSize == 256, "public_key_size")
    ensure(hardware.attestationIdModel == model && hardware.osVersion != null, "device_scope")
    return mapOf(
        "public_key_der" to encoder.encodeToString(publicKey.encoded),
        "hardware" to result.securityLevel.name,
        "attested_os_version" to hardware.osVersion.toString(),
        "attested_model" to model,
    )
}

fun main(args: Array<String>) {
    try {
        ensure(args.size == 1, "input")
        val request = gson.fromJson(Files.readString(Path.of(args[0])), JsonObject::class.java)
        val nonce = decoder.decode(request["nonce"].asString)
        val signing = HexFormat.of().parseHex(request["signer"].asString)
        val chain = request.getAsJsonArray("chain").map { decoder.decode(it.asString) }
        val denied = request.getAsJsonArray("denied").map { it.asString }.toSet()
        ensure(nonce.size == 32 && signing.size == 32, "input")
        val accepted = verify(chain, nonce, signing, request["version"].asLong, request["model"].asString, denied)
        ensure(chain.isNotEmpty(), "chain_length")
        fun reject(name: String, attempt: () -> Unit) {
            try {
                attempt()
            } catch (_: Denial) {
                return
            } catch (_: java.security.cert.CertificateException) {
                return
            }
            throw Denial("negative_" + name)
        }
        val parameters = request["version"].asLong
        val model = request["model"].asString
        reject("wrong_nonce") {
            val wrong = nonce.clone().also { it[0] = (it[0].toInt() xor 1).toByte() }
            verify(chain, wrong, signing, parameters, model, denied)
        }
        reject("wrong_signer") {
            val wrong = signing.clone().also { it[0] = (it[0].toInt() xor 1).toByte() }
            verify(chain, nonce, wrong, parameters, model, denied)
        }
        reject("missing_chain") { verify(emptyList(), nonce, signing, parameters, model, denied) }
        reject("tampered_chain") {
            val wrong = chain.first().clone().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
            verify(listOf(wrong) + chain.drop(1), nonce, signing, parameters, model, denied)
        }
        reject("status") {
            val leaf = CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(chain.first())) as X509Certificate
            verify(chain, nonce, signing, parameters, model, denied + leaf.serialNumber.toString(16))
        }
        println(gson.toJson(accepted))
    } catch (failure: Denial) {
        System.err.println("Work qualification denied: " + failure.reason)
        exitProcess(1)
    } catch (_: Exception) {
        System.err.println("Work qualification denied: malformed or unavailable verifier input")
        exitProcess(1)
    }
}
