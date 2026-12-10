package com.jagnn.fraudshield.data.repository

import android.net.Uri
import com.jagnn.fraudshield.data.api.RetrofitClient
import com.jagnn.fraudshield.data.model.AuditItem
import com.jagnn.fraudshield.data.model.BlacklistBlockRequest
import com.jagnn.fraudshield.data.model.ClientActionDto
import com.jagnn.fraudshield.data.model.MerchantDto
import com.jagnn.fraudshield.data.model.MerchantRegisterRequest
import com.jagnn.fraudshield.data.model.QRAnalyzeRequest
import com.jagnn.fraudshield.data.model.QRAnalyzeResponse
import com.jagnn.fraudshield.utils.UPIIntentHandler
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

class FraudRepository {

    private val _auditList = MutableStateFlow<List<AuditItem>>(createInitialSampleAudits())
    val auditList: StateFlow<List<AuditItem>> = _auditList.asStateFlow()

    suspend fun analyzeQR(
        qrData: String,
        baseUrl: String,
        latitude: Double? = null,
        longitude: Double? = null,
        accuracyM: Float? = null,
        source: String = "camera"
    ): Result<QRAnalyzeResponse> {
        return try {
            val api = RetrofitClient.getService(baseUrl)
            val response = api.analyzeQR(
                QRAnalyzeRequest(
                    qrRaw = qrData,
                    source = source,
                    latitude = latitude,
                    longitude = longitude,
                    accuracyM = accuracyM
                )
            )
            if (response.isSuccessful && response.body() != null) {
                val body = response.body()!!
                recordAudit(qrData, body)
                Result.success(body)
            } else {
                // If server returns error, perform on-device emergency triage
                val fallback = performLocalFallbackAnalysis(qrData)
                recordAudit(qrData, fallback)
                Result.success(fallback)
            }
        } catch (e: Exception) {
            // Local on-device safety fallback if offline
            val fallback = performLocalFallbackAnalysis(qrData)
            recordAudit(qrData, fallback)
            Result.success(fallback)
        }
    }

    suspend fun reportBlockToServer(
        entity: String,
        entityType: String,
        reason: String,
        riskScore: Float,
        baseUrl: String
    ) {
        try {
            val api = RetrofitClient.getService(baseUrl)
            api.blockEntityOnServer(
                BlacklistBlockRequest(
                    entity = entity,
                    entityType = entityType,
                    reason = reason,
                    riskScore = riskScore
                )
            )
        } catch (_: Exception) {
            // Device blacklist already persisted locally; backend sync is best-effort
        }
    }

    suspend fun registerMerchantCounter(
        shopName: String,
        rawQrOrVpa: String,
        latitude: Double,
        longitude: Double,
        baseUrl: String
    ): Result<String> {
        return try {
            val trimmed = rawQrOrVpa.trim()
            val req = if (trimmed.startsWith("upi://", ignoreCase = true)) {
                MerchantRegisterRequest(
                    shopName = shopName.trim(),
                    rawQr = trimmed,
                    latitude = latitude,
                    longitude = longitude
                )
            } else {
                MerchantRegisterRequest(
                    shopName = shopName.trim(),
                    officialVpa = trimmed,
                    latitude = latitude,
                    longitude = longitude
                )
            }
            val api = RetrofitClient.getService(baseUrl)
            val resp = api.registerMerchant(req)
            if (resp.isSuccessful && resp.body() != null) {
                Result.success(resp.body()!!.message.ifBlank { "Store QR bound to GPS location!" })
            } else if (resp.code() == 404) {
                Result.failure(
                    Exception(
                        "Endpoint not found on server (404). The connected backend needs to be redeployed with the latest code, or switch Backend URL in Settings to your local server."
                    )
                )
            } else {
                Result.failure(Exception("Registration failed (${resp.code()}): ${resp.errorBody()?.string() ?: "Server error"}"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun fetchRegisteredMerchants(baseUrl: String): Result<List<MerchantDto>> {
        return try {
            val api = RetrofitClient.getService(baseUrl)
            val resp = api.getRegisteredMerchants()
            if (resp.isSuccessful && resp.body() != null) {
                Result.success(resp.body()!!.merchants)
            } else {
                Result.failure(Exception("Could not load merchants (${resp.code()})"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun deleteRegisteredMerchant(merchantId: Int, baseUrl: String): Boolean {
        return try {
            RetrofitClient.getService(baseUrl).deleteMerchant(merchantId).isSuccessful
        } catch (_: Exception) {
            false
        }
    }

    private fun recordAudit(qrData: String, response: QRAnalyzeResponse) {
        val parsed = parseUpiParams(qrData)
        val item = AuditItem(
            id = UUID.randomUUID().toString(),
            payeeName = parsed["pn"] ?: (if (qrData.startsWith("http")) "Web URL" else "Direct Transfer"),
            payeeUpi = parsed["pa"] ?: (if (qrData.length > 32) qrData.take(32) + "…" else qrData),
            amount = parsed["am"] ?: "0.00",
            rawQr = qrData,
            decision = response.decision,
            riskScore = response.riskScore,
            reasons = response.displayReasons,
            timestamp = System.currentTimeMillis()
        )
        val current = _auditList.value.toMutableList()
        current.add(0, item)
        _auditList.value = current.take(20)
    }

    private fun performLocalFallbackAnalysis(qrData: String): QRAnalyzeResponse {
        val trimmed = qrData.trim()
        val lower = trimmed.lowercase()

        // 1. Reverse-collect UPI scam trap
        if (lower.contains("mode=collect") || lower.startsWith("upi://collect") || lower.contains("intent=collect")) {
            return QRAnalyzeResponse(
                decision = "BLOCK",
                riskScore = 0.95f,
                payloadType = "COLLECT_SCAM",
                summaryReason = "On-device shield: Reverse collect request scam detected!",
                reasons = listOf("On-device shield: Reverse collect request scam detected!"),
                clientAction = ClientActionDto(allowProceed = false, showWarning = false, warningMessage = "Collect request scam blocked.")
            )
        }

        // 2. UPI / Payment payloads (upi:// or plain VPA)
        val isPlainVpa = !trimmed.contains("=") && trimmed.contains("@") && !trimmed.contains(" ") && !UPIIntentHandler.isWebUrl(trimmed)
        if (lower.startsWith("upi://") || isPlainVpa) {
            val params = if (lower.startsWith("upi://")) parseUpiParams(trimmed) else emptyMap()
            val vpaLower = (params["pa"] ?: if (isPlainVpa) trimmed else "").lowercase()
            val amountVal = params["am"]?.toDoubleOrNull()
            val hasUrgentWord = listOf("quick", "fast", "urgent", "lottery", "cash", "mule").any { vpaLower.contains(it) }
            val isKnownMule = vpaLower in setOf(
                "rahul_kumar88@ybl", "fresh_mule77@okaxis", "quick_crypto_p2p@upi", "urgent_bill_collect@ibl"
            )

            return when {
                isKnownMule -> QRAnalyzeResponse(
                    decision = "BLOCK",
                    riskScore = 0.92f,
                    payloadType = "UPI",
                    targetEntity = vpaLower,
                    summaryReason = "On-device shield: Recipient matches known fraud mule registry.",
                    reasons = listOf("Recipient VPA matches offline fraud syndicate blacklist."),
                    clientAction = ClientActionDto(allowProceed = false, showWarning = false, warningMessage = "Known fraud mule blocked.")
                )
                hasUrgentWord || (amountVal != null && amountVal > 25000.0) -> QRAnalyzeResponse(
                    decision = "WARN",
                    riskScore = 0.62f,
                    payloadType = "UPI",
                    targetEntity = vpaLower.ifEmpty { null },
                    summaryReason = "Offline Caution: High-value or urgent-keyword transfer. Verify recipient carefully.",
                    reasons = listOf("High transfer amount or suspicious VPA token detected while backend is offline."),
                    clientAction = ClientActionDto(allowProceed = false, showWarning = true, warningMessage = "Verify recipient carefully before paying.")
                )
                else -> QRAnalyzeResponse(
                    decision = "ALLOW",
                    riskScore = 0.08f,
                    payloadType = "UPI",
                    targetEntity = vpaLower.ifEmpty { null },
                    summaryReason = "Verified Safe (Offline): Standard UPI QR with no anomalous parameters.",
                    reasons = listOf("Standard UPI payment parameters verified on-device."),
                    clientAction = ClientActionDto(allowProceed = true, showWarning = false)
                )
            }
        }

        // 3. Normal & Phishing Web URLs (when backend is unreachable)
        if (UPIIntentHandler.isWebUrl(trimmed)) {
            val normalizedUrl = if (lower.startsWith("http://") || lower.startsWith("https://")) trimmed else "https://$trimmed"
            val parsed = Uri.parse(normalizedUrl)
            val host = (parsed.host ?: "").lowercase().substringBefore(":")
            val tld = host.substringAfterLast(".", "")

            val trustedDomains = setOf(
                "google.com", "google.co.in", "youtube.com", "youtu.be", "wikipedia.org",
                "github.com", "microsoft.com", "apple.com", "amazon.in", "amazon.com",
                "flipkart.com", "sbi.co.in", "onlinesbi.sbi", "hdfcbank.com", "icicibank.com",
                "axisbank.com", "kotak.com", "paytm.com", "phonepe.com", "npci.org.in",
                "bhimupi.org.in", "uidai.gov.in", "irctc.co.in", "india.gov.in"
            )
            val isTrustedHost = trustedDomains.any { host == it || host.endsWith(".$it") } ||
                tld in setOf("gov", "edu") || host.endsWith(".gov.in") || host.endsWith(".ac.in")

            if (isTrustedHost && !lower.startsWith("http://")) {
                return QRAnalyzeResponse(
                    decision = "ALLOW",
                    riskScore = 0.04f,
                    payloadType = "URL",
                    targetEntity = host,
                    summaryReason = "Offline Safeguard: Recognized trusted domain ($host).",
                    reasons = listOf("Authoritative trusted domain verified on-device."),
                    clientAction = ClientActionDto(allowProceed = true, showWarning = false)
                )
            }

            val suspiciousTlds = setOf(
                "xyz", "top", "ru", "work", "club", "biz", "cn", "vn",
                "cc", "tk", "ml", "ga", "cf", "gq", "info", "loan", "site", "online", "click", "vip"
            )
            val brands = listOf("paypal", "apple", "google", "paytm", "sbi", "hdfc", "icici", "phonepe", "amazon", "microsoft", "netflix")
            val lureTokens = listOf("login", "verify", "update", "bank", "account", "secure", "kyc", "otp", "password", "confirm", "refund", "billing")

            val hasSuspiciousTld = tld in suspiciousTlds
            val isIpHost = Regex("^(?:\\d{1,3}\\.){3}\\d{1,3}$").matches(host)
            val hasAtUserInfo = parsed.userInfo != null || trimmed.substringBefore("/").contains("@")
            val isCleartextHttp = lower.startsWith("http://")
            val hasBrandSpoof = brands.any { lower.contains(it) } && (host.count { it == '-' } >= 1 || lureTokens.any { lower.contains(it) })
            val hyphenCount = host.count { it == '-' }

            return when {
                hasSuspiciousTld || isIpHost || hasAtUserInfo || hasBrandSpoof || (isCleartextHttp && lureTokens.any { lower.contains(it) }) -> {
                    QRAnalyzeResponse(
                        decision = "BLOCK",
                        riskScore = 0.92f,
                        payloadType = "URL",
                        targetEntity = host.ifEmpty { trimmed },
                        summaryReason = "On-device shield: High-risk phishing URL pattern detected ($host).",
                        reasons = listOf("On-device perimeter detected suspicious TLD, IP host, cleartext link, or brand spoofing."),
                        clientAction = ClientActionDto(allowProceed = false, showWarning = false, warningMessage = "Malicious URL blocked.")
                    )
                }
                isCleartextHttp || hyphenCount >= 2 || lureTokens.any { lower.contains(it) } -> {
                    QRAnalyzeResponse(
                        decision = "WARN",
                        riskScore = 0.60f,
                        payloadType = "URL",
                        targetEntity = host.ifEmpty { trimmed },
                        summaryReason = "Offline Caution: Unverified web link ($host) uses insecure HTTP or login keywords.",
                        reasons = listOf("Backend offline: Verify website authenticity carefully before opening."),
                        clientAction = ClientActionDto(allowProceed = false, showWarning = true, warningMessage = "Unverified link detected offline. Proceed with caution.")
                    )
                }
                else -> {
                    QRAnalyzeResponse(
                        decision = "WARN",
                        riskScore = 0.45f,
                        payloadType = "URL",
                        targetEntity = host.ifEmpty { trimmed },
                        summaryReason = "Offline Caution: Unverified domain ($host). Backend server is offline for full ML check.",
                        reasons = listOf("Connect backend server for full PhishTank & Random Forest URL verification."),
                        clientAction = ClientActionDto(allowProceed = false, showWarning = true, warningMessage = "Domain unverified offline. Confirm before opening.")
                    )
                }
            }
        }

        // 4. Non-URL, non-payment plain text (Wi-Fi config, plain notes, etc.)
        return QRAnalyzeResponse(
            decision = "WARN",
            riskScore = 0.42f,
            payloadType = "UNKNOWN",
            summaryReason = "Unrecognized QR format: Plain text payload (neither a UPI payment nor a web URL).",
            reasons = listOf("Informational plain text QR payload — verify content before acting."),
            clientAction = ClientActionDto(allowProceed = false, showWarning = true, warningMessage = "Unrecognized plain text QR payload.")
        )
    }

    fun parseUpiParams(qrData: String): Map<String, String> {
        if (!qrData.startsWith("upi://pay")) return emptyMap()
        val map = mutableMapOf<String, String>()
        try {
            val uri = Uri.parse(qrData)
            uri.queryParameterNames.forEach { key ->
                uri.getQueryParameter(key)?.let { value ->
                    map[key] = value
                }
            }
        } catch (_: Exception) {}
        return map
    }

    private fun createInitialSampleAudits(): List<AuditItem> {
        return listOf(
            AuditItem(
                id = "1",
                payeeName = "DMart Supermarket",
                payeeUpi = "dmart_retail@hdfc",
                amount = "840.00",
                rawQr = "upi://pay?pa=dmart_retail@hdfc&pn=DMart%20Supermarket&am=840.00",
                decision = "ALLOW",
                riskScore = 0.04f,
                reasons = listOf("Verified Merchant with clean graph history.")
            ),
            AuditItem(
                id = "2",
                payeeName = "FastCash Collect",
                payeeUpi = "mule_88291@ybl",
                amount = "14,500.00",
                rawQr = "upi://pay?pa=mule_88291@ybl&pn=FastCash&am=14500&mode=01",
                decision = "BLOCK",
                riskScore = 0.96f,
                reasons = listOf("Reverse-charge scam & money-mule syndicate tie.")
            ),
            AuditItem(
                id = "3",
                payeeName = "Sharmaji Kirana",
                payeeUpi = "sharma_kirana@icici",
                amount = "210.00",
                rawQr = "upi://pay?pa=sharma_kirana@icici&pn=Sharmaji&am=210.00",
                decision = "ALLOW",
                riskScore = 0.06f,
                reasons = listOf("Trusted local retail store.")
            )
        )
    }
}

