package com.jagnn.fraudshield.utils

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.widget.Toast

enum class UpiLaunchOutcome {
    SUCCESS,
    SUBMITTED,
    FAILED_OR_CANCELLED
}

object UPIIntentHandler {

    private val KNOWN_UPI_APPS = listOf(
        "com.google.android.apps.nbu.paisa.user",
        "com.phonepe.app",
        "net.one97.paytm",
        "in.org.npci.upiapp",
        "in.amazon.mShop.android.shopping",
        "com.whatsapp",
        "com.dreamplug.androidapp",
        "com.naviapp",
        "money.super.upi"
    )

    private val WEB_URL_REGEX = Regex(
        "^(?:https?://|www\\.|" +
            "(?:[a-zA-Z0-9-]+\\.)+(?:com|org|in|net|xyz|top|ru|io|site|online|club|biz|" +
            "tk|ml|ga|cf|gq|cc|info|loan|work|cn|vn|me|co|ai|gov|edu|ly|gg|to|link|shop|click|app|dev|vip|store|tech)(?:[:/?#]|$)|" +
            "(?:\\d{1,3}\\.){3}\\d{1,3}(?:[:/?#]|$))",
        RegexOption.IGNORE_CASE
    )

    /**
     * Inspects a string to determine if it is a Web URL rather than a pure UPI scheme.
     */
    fun isWebUrl(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.contains(" ")) return false
        if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
            return true
        }
        if (trimmed.startsWith("www.", ignoreCase = true)) {
            return true
        }
        // Distinguish plain UPI VPA (user.name@bank) from web URLs (razorpay.me/@user has '@' after '/')
        val hostPart = trimmed.substringBefore("/")
        if (hostPart.contains("@")) return false
        return WEB_URL_REGEX.containsMatchIn(trimmed)
    }

    /**
     * Safely opens a verified URL in an EXTERNAL web browser (Chrome, Firefox, etc.).
     * Uses a 4-strategy approach to guarantee the URL never loops back to FraudShield
     * when FraudShield is set as the device's default browser.
     *
     * Enforces strict device-level blacklist interception: if blacklisted, browser is NEVER opened!
     */
    fun launchSafeUrl(context: Context, rawUrl: String) {
        val trimmed = rawUrl.trim()
        if (com.jagnn.fraudshield.data.repository.DeviceBlacklistManager.isBlocked(trimmed)) {
            Toast.makeText(
                context,
                "🔒 Hard Blocked: This URL is permanently blacklisted on this device. Browser opening is prohibited.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        val normalizedUrl = if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
            trimmed
        } else {
            "https://$trimmed"
        }

        // ── Strategy 1: Try Chrome directly (installed on 99%+ of Android devices) ──
        try {
            val chromeIntent = Intent(Intent.ACTION_VIEW, Uri.parse(normalizedUrl)).apply {
                setPackage("com.android.chrome")
                addCategory(Intent.CATEGORY_BROWSABLE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (chromeIntent.resolveActivity(context.packageManager) != null) {
                context.startActivity(chromeIntent)
                return
            }
        } catch (_: Exception) { /* Chrome not installed or disabled, try next strategy */ }

        // ── Strategy 2: Try other well-known & OEM browsers ──
        val knownBrowsers = listOf(
            "org.mozilla.firefox",
            "com.sec.android.app.sbrowser",
            "com.brave.browser",
            "com.opera.browser",
            "com.microsoft.emmx",
            "com.mi.globalbrowser",
            "com.android.browser",
            "com.heytap.browser",
            "com.coloros.browser",
            "com.vivo.browser",
            "com.duckduckgo.mobile.android"
        )
        for (pkg in knownBrowsers) {
            if (pkg == context.packageName) continue
            try {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(normalizedUrl)).apply {
                    setPackage(pkg)
                    addCategory(Intent.CATEGORY_BROWSABLE)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (intent.resolveActivity(context.packageManager) != null) {
                    context.startActivity(intent)
                    return
                }
            } catch (_: Exception) { /* This browser not installed, try next */ }
        }

        // ── Strategy 3: Query PackageManager for ANY external browser ──
        try {
            val genericIntent = Intent(Intent.ACTION_VIEW, Uri.parse(normalizedUrl)).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
            }
            val pm = context.packageManager
            val activities = pm.queryIntentActivities(genericIntent, PackageManager.MATCH_DEFAULT_ONLY)
            val externalBrowser = activities.firstOrNull {
                val pkg = it.activityInfo.packageName
                pkg != context.packageName && pkg != "android"
            }
            if (externalBrowser != null) {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(normalizedUrl)).apply {
                    setPackage(externalBrowser.activityInfo.packageName)
                    addCategory(Intent.CATEGORY_BROWSABLE)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                return
            }
        } catch (_: Exception) { /* Query failed, try next strategy */ }

        // ── Strategy 4: Chooser dialog that explicitly excludes FraudShield ──
        try {
            val chooserBase = Intent(Intent.ACTION_VIEW, Uri.parse(normalizedUrl)).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val chooser = Intent.createChooser(chooserBase, "Open in browser").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            // Exclude FraudShield from the chooser list (API 24+)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val selfComponent = ComponentName(
                    context.packageName,
                    "com.jagnn.fraudshield.MainActivity"
                )
                chooser.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(selfComponent))
            }
            context.startActivity(chooser)
        } catch (e: Exception) {
            Toast.makeText(context, "No web browser found to open link.", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Extracts and cleans the Payee VPA (e.g. shop@okicici) from a UPI URI, payment URL, or plain VPA.
     */
    fun extractPayeeVpa(rawPayload: String): String? {
        val trimmed = rawPayload.trim()
        if (trimmed.isEmpty()) return null

        val candidate = when {
            trimmed.startsWith("upi://", ignoreCase = true) ||
                trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true) -> {
                val parsed = Uri.parse(trimmed)
                parsed.getQueryParameter("pa")?.trim()
            }
            trimmed.contains("pa=", ignoreCase = true) -> {
                Uri.parse("upi://pay?$trimmed").getQueryParameter("pa")?.trim()
            }
            !trimmed.contains("=") && trimmed.contains("@") && !trimmed.contains(" ") -> trimmed
            else -> null
        } ?: return null

        val cleanVpa = Uri.decode(candidate).replace("\\s+".toRegex(), "")
        return if (cleanVpa.contains("@") && cleanVpa.length >= 4) cleanVpa else null
    }

    /**
     * Returns true ONLY for dynamic signed merchant checkout intents (contains both `sign=` and `tr=`
     * and is not a static printed counter QR `mode=02`), which NPCI permits for automatic ACTION_VIEW launch.
     */
    fun isDirectIntentSupported(rawPayload: String): Boolean {
        val trimmed = rawPayload.trim()
        if (!trimmed.startsWith("upi://", ignoreCase = true) && !trimmed.contains("pa=", ignoreCase = true)) {
            return false
        }
        val normalized = when {
            trimmed.startsWith("upi://", ignoreCase = true) -> "upi://" + trimmed.substring(6)
            trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            else -> "upi://pay?$trimmed"
        }
        val parsed = Uri.parse(normalized)
        val hasSign = !parsed.getQueryParameter("sign").isNullOrBlank()
        val hasTxnRef = !parsed.getQueryParameter("tr").isNullOrBlank()
        val mode = parsed.getQueryParameter("mode")?.trim()
        return hasSign && hasTxnRef && mode != "02"
    }

    /**
     * Copies the verified payee VPA to the Android clipboard so the user can paste & pay
     * in Google Pay / PhonePe even if NPCI restricts third-party ACTION_VIEW intents for P2P/Static QRs.
     */
    fun copyVpaToClipboard(context: Context, rawPayloadOrVpa: String): String? {
        val vpa = extractPayeeVpa(rawPayloadOrVpa) ?: return null
        return try {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            clipboard?.setPrimaryClip(ClipData.newPlainText("Verified UPI ID", vpa))
            vpa
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Builds a sanitized NPCI-compatible `upi://` URI.
     * - Fixes `%40` encoding inside `pa=` (keeps literal `@`, preventing "Incorrect UPI ID" errors)
     * - Normalizes uppercase `UPI://` scheme to `upi://`
     * - Preserves cryptographic `sign=` intact when present; otherwise removes conflicting static-scan flags
     */
    fun buildSanitizedUpiUri(rawQrOrUpiString: String): Uri? {
        val trimmed = rawQrOrUpiString.trim()
        if (trimmed.isEmpty()) return null

        // Plain VPA address (e.g., merchant@icici) -> keep '@' unencoded!
        if (!trimmed.contains("=") && trimmed.contains("@") && !trimmed.contains(" ") && !isWebUrl(trimmed)) {
            val cleanVpa = Uri.decode(trimmed).replace("\\s+".toRegex(), "")
            return Uri.parse("upi://pay?pa=${Uri.encode(cleanVpa, "@._-")}&cu=INR")
        }

        val rawUpiString = when {
            trimmed.startsWith("upi://", ignoreCase = true) -> {
                "upi://" + trimmed.substring(6)
            }
            (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) &&
                (trimmed.contains("pa=", ignoreCase = true) || trimmed.contains("pn=", ignoreCase = true)) -> {
                val parsed = Uri.parse(trimmed)
                val query = parsed.encodedQuery
                if (!query.isNullOrEmpty() && query.contains("pa=", ignoreCase = true)) {
                    "upi://pay?$query"
                } else {
                    return null
                }
            }
            isWebUrl(trimmed) -> return null
            trimmed.contains("pa=", ignoreCase = true) -> "upi://pay?$trimmed"
            else -> return null
        }

        val parsed = Uri.parse(rawUpiString)
        val rawQuery = parsed.encodedQuery ?: return parsed
        val hasSignature = parsed.queryParameterNames.any { it.equals("sign", ignoreCase = true) }

        // If gateway signature is present, never reorder or drop signed params; only normalize UPI scheme and %40 in pa=
        if (hasSignature) {
            val fixedQuery = rawQuery.replace(Regex("(?i)(^|&)pa=([^&]+)")) { match ->
                val prefix = match.groupValues[1]
                val decodedVpa = Uri.decode(match.groupValues[2]).replace("\\s+".toRegex(), "")
                "${prefix}pa=${Uri.encode(decodedVpa, "@._-")}"
            }
            val authority = parsed.authority?.lowercase() ?: "pay"
            return Uri.parse("upi://$authority?$fixedQuery")
        }

        // Unsigned / P2P / static QR: rebuild clean intent query with literal '@' and without camera-only flags
        val cleanParams = linkedMapOf<String, String>()
        val allowedParams = listOf("pa", "pn", "mc", "tr", "tid", "am", "cu", "tn", "mam", "url", "aid")
        for (key in allowedParams) {
            val valStr = parsed.getQueryParameter(key)?.trim()
            if (!valStr.isNullOrEmpty()) {
                cleanParams[key] = if (key == "pa") {
                    Uri.decode(valStr).replace("\\s+".toRegex(), "")
                } else {
                    valStr
                }
            }
        }

        if (!cleanParams.containsKey("pa")) {
            return parsed
        }
        if (!cleanParams.containsKey("cu")) {
            cleanParams["cu"] = "INR"
        }

        val encodedQuery = cleanParams.entries.joinToString("&") { (k, v) ->
            val encodedVal = if (k == "pa") Uri.encode(v, "@._-") else Uri.encode(v)
            "$k=$encodedVal"
        }
        val authority = if (parsed.authority.equals("collect", ignoreCase = true)) "collect" else "pay"
        return Uri.parse("upi://$authority?$encodedQuery")
    }

    /**
     * Builds the Android Intent for launching a UPI payment app.
     * Note: `useNewTaskFlag` MUST be false when launching via `ActivityResultLauncher` so Google Pay
     * receives our valid `callingPackage` per NPCI Android Intent requirements and returns payment status.
     */
    fun buildUpiLaunchIntent(
        context: Context,
        rawQrOrUpiString: String,
        useNewTaskFlag: Boolean = false
    ): Intent? {
        val trimmed = rawQrOrUpiString.trim()
        if (com.jagnn.fraudshield.data.repository.DeviceBlacklistManager.isBlocked(trimmed)) {
            Toast.makeText(
                context,
                "🔒 Hard Blocked: This transaction target is permanently blacklisted on this device.",
                Toast.LENGTH_LONG
            ).show()
            return null
        }

        val uri = buildSanitizedUpiUri(trimmed)
        if (uri == null) {
            if (isWebUrl(trimmed) || trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
                launchSafeUrl(context, trimmed)
            } else {
                Toast.makeText(context, "Invalid payment payload format.", Toast.LENGTH_SHORT).show()
            }
            return null
        }

        val baseIntent = Intent(Intent.ACTION_VIEW, uri).apply {
            if (useNewTaskFlag) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        val pm = context.packageManager

        // 1. Check if user already has an external default UPI app
        val resolvedDefault = pm.resolveActivity(baseIntent, PackageManager.MATCH_DEFAULT_ONLY)
        val defaultPkg = resolvedDefault?.activityInfo?.packageName
        if (defaultPkg != null &&
            defaultPkg != context.packageName &&
            defaultPkg != "android" &&
            !defaultPkg.contains("resolver", ignoreCase = true)
        ) {
            return Intent(Intent.ACTION_VIEW, uri).apply {
                setPackage(defaultPkg)
                if (useNewTaskFlag) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }

        // 2. Query installed UPI apps excluding FraudShield itself
        val upiActivities = pm.queryIntentActivities(baseIntent, PackageManager.MATCH_DEFAULT_ONLY)
            .filter {
                val pkg = it.activityInfo.packageName
                pkg != context.packageName && pkg != "android"
            }

        if (upiActivities.size == 1) {
            val singlePkg = upiActivities.first().activityInfo.packageName
            return Intent(Intent.ACTION_VIEW, uri).apply {
                setPackage(singlePkg)
                if (useNewTaskFlag) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }

        if (upiActivities.isNotEmpty()) {
            val chooser = Intent.createChooser(baseIntent, "Pay with UPI").apply {
                if (useNewTaskFlag) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val selfComponent = ComponentName(
                    context.packageName,
                    "com.jagnn.fraudshield.MainActivity"
                )
                chooser.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(selfComponent))
            }
            return chooser
        }

        // 3. Fallback: probe popular Indian UPI apps explicitly
        for (pkg in KNOWN_UPI_APPS) {
            try {
                val pkgIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                    setPackage(pkg)
                    if (useNewTaskFlag) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (pkgIntent.resolveActivity(pm) != null) {
                    return pkgIntent
                }
            } catch (_: Exception) {}
        }

        // 4. Last resort chooser (excluding FraudShield)
        val chooser = Intent.createChooser(baseIntent, "Pay with UPI").apply {
            if (useNewTaskFlag) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val selfComponent = ComponentName(
                context.packageName,
                "com.jagnn.fraudshield.MainActivity"
            )
            chooser.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(selfComponent))
        }
        return chooser
    }

    /**
     * Parses NPCI UPI Intent result extras returned via ActivityResultLauncher.
     */
    fun parseUpiResultStatus(resultCode: Int, data: Intent?): UpiLaunchOutcome {
        val rawResponse = (
            data?.getStringExtra("response")
                ?: data?.getStringExtra("Status")
                ?: data?.getStringExtra("status")
                ?: ""
            ).uppercase()

        return when {
            rawResponse.contains("STATUS=SUCCESS") || rawResponse == "SUCCESS" -> UpiLaunchOutcome.SUCCESS
            rawResponse.contains("STATUS=SUBMITTED") || rawResponse == "SUBMITTED" -> UpiLaunchOutcome.SUBMITTED
            resultCode == Activity.RESULT_OK && rawResponse.isEmpty() -> UpiLaunchOutcome.SUCCESS
            else -> UpiLaunchOutcome.FAILED_OR_CANCELLED
        }
    }

    /**
     * Opens Google Pay (or another installed UPI app) cleanly on its home screen so the user
     * can paste the verified VPA via "Pay UPI ID" when direct P2P/Static intents are blocked by NPCI.
     */
    fun openUpiAppHome(
        context: Context,
        preferredPackage: String = "com.google.android.apps.nbu.paisa.user"
    ): Boolean {
        val pm = context.packageManager
        val candidates = listOf(preferredPackage) + KNOWN_UPI_APPS.filter { it != preferredPackage }
        for (pkg in candidates) {
            try {
                val launchIntent = pm.getLaunchIntentForPackage(pkg)
                if (launchIntent != null) {
                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(launchIntent)
                    return true
                }
            } catch (_: Exception) {}
        }
        Toast.makeText(context, "No UPI payment application found on device.", Toast.LENGTH_LONG).show()
        return false
    }

    /**
     * Safely redirects to installed UPI payment apps (Google Pay, PhonePe, Paytm, BHIM).
     * Automatically copies the verified UPI ID to the clipboard and adds `FLAG_ACTIVITY_NEW_TASK`
     * only when launched outside an Activity context.
     */
    fun launchUpiPayment(context: Context, rawQrOrUpiString: String) {
        val trimmed = rawQrOrUpiString.trim()
        try {
            copyVpaToClipboard(context, trimmed)
            val intent = buildUpiLaunchIntent(
                context = context,
                rawQrOrUpiString = trimmed,
                useNewTaskFlag = context !is Activity
            ) ?: return
            context.startActivity(intent)
        } catch (e: Exception) {
            if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
                launchSafeUrl(context, trimmed)
            } else {
                Toast.makeText(context, "No UPI payment application found on device.", Toast.LENGTH_LONG).show()
            }
        }
    }
}
