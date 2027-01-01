package za.co.teambeast.phoneguard

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.admin.DevicePolicyManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.os.Build
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

enum class Severity(val weight: Int, val label: String) {
    CRITICAL(30, "Critical"),
    HIGH(15, "High"),
    MEDIUM(8, "Medium"),
    LOW(3, "Low")
}

data class FlaggedApp(val packageName: String, val appName: String)

enum class FindingAction {
    OPEN_ACCESSIBILITY_SETTINGS,
    OPEN_SECURITY_SETTINGS,
    OPEN_BLUETOOTH_SETTINGS,
    OPEN_NETWORK_SETTINGS,
    OPEN_DEVELOPER_SETTINGS
}

data class SecurityFinding(
    val id: String,
    val severity: Severity,
    val title: String,
    val detail: String,
    val remediation: String,
    val flaggedApps: List<FlaggedApp> = emptyList(),
    val notes: List<String> = emptyList(),
    val action: FindingAction? = null
)

data class SecurityReport(
    val findings: List<SecurityFinding>,
    val score: Int,
    val level: Level
) {
    enum class Level(val title: String, val subtitle: String) {
        SECURE("Good Posture", "No high-risk exposure detected during this scan."),
        CAUTION("Review Suggested", "Minor hardening items found on this device."),
        AT_RISK("Action Needed", "Risky permissions or network settings detected."),
        COMPROMISED("High Exposure", "A critical capability (such as screen-reading access) is active.")
    }

    companion object {
        fun from(findings: List<SecurityFinding>): SecurityReport {
            val sorted = findings.sortedBy { it.severity.ordinal }
            val penalty = sorted.sumOf { it.severity.weight }
            val score = (100 - penalty).coerceIn(0, 100)
            val level = when {
                sorted.any { it.severity == Severity.CRITICAL } -> Level.COMPROMISED
                score >= 90 -> Level.SECURE
                score >= 70 -> Level.CAUTION
                else -> Level.AT_RISK
            }
            return SecurityReport(sorted, score, level)
        }
    }
}

class SecurityAuditor(private val context: Context) {
    suspend fun audit(): SecurityReport = withContext(Dispatchers.IO) {
        val findings = buildList {
            addAll(BluetoothChecks.audit(context))
            addAll(WifiChecks.audit(context))
            addAll(AppTrustChecks.audit(context))
            addAll(DeviceIntegrityChecks.audit(context))
        }
        SecurityReport.from(findings)
    }
}

private object BluetoothChecks {
    @SuppressLint("MissingPermission")
    fun audit(context: Context): List<SecurityFinding> = runCatching {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            ?: return emptyList()

        if (!canReadBluetooth(context)) {
            return listOf(
                SecurityFinding(
                    id = "bt_unknown",
                    severity = Severity.LOW,
                    title = "Bluetooth exposure not checked",
                    detail = "Grant Nearby devices permission if you want TeamBeast Guard to check Bluetooth discoverability and paired devices.",
                    remediation = "Tap 'Enable Bluetooth Check' above or grant Nearby devices in Settings."
                )
            )
        }
        if (!adapter.isEnabled) return emptyList()

        buildList {
            if (adapter.scanMode == BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE) {
                add(
                    SecurityFinding(
                        id = "bt_discoverable",
                        severity = Severity.HIGH,
                        title = "Bluetooth is currently discoverable",
                        detail = "Nearby devices can see this phone and initiate pairing requests.",
                        remediation = "Turn off Bluetooth discoverability when you are done pairing.",
                        action = FindingAction.OPEN_BLUETOOTH_SETTINGS
                    )
                )
            }
            val bonded = adapter.bondedDevices.orEmpty()
            if (bonded.isNotEmpty()) {
                add(
                    SecurityFinding(
                        id = "bt_bonded",
                        severity = Severity.LOW,
                        title = "${bonded.size} paired Bluetooth device(s)",
                        detail = "Paired devices can reconnect automatically when in range.",
                        remediation = "Review Connected devices and forget anything you no longer recognise.",
                        notes = bonded.map { d ->
                            val label = runCatching { d.name }.getOrNull().orEmpty()
                            if (label.isNotBlank()) "$label (${d.address})" else d.address
                        },
                        action = FindingAction.OPEN_BLUETOOTH_SETTINGS
                    )
                )
            }
        }
    }.getOrElse { emptyList() }

    private fun canReadBluetooth(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
}

private object WifiChecks {
    fun audit(context: Context): List<SecurityFinding> = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
        val network = cm.activeNetwork ?: return emptyList()
        val caps = cm.getNetworkCapabilities(network) ?: return emptyList()
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return emptyList()
        buildList {
            networkSecurityFinding(caps)?.let(::add)
            vpnFinding(caps)?.let(::add)
            privateDnsFinding(cm, network)?.let(::add)
        }
    }.getOrElse { emptyList() }

    private fun networkSecurityFinding(caps: NetworkCapabilities): SecurityFinding? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        val wifiInfo = caps.transportInfo as? WifiInfo
            ?: return SecurityFinding(
                id = "wifi_unknown",
                severity = Severity.LOW,
                title = "Wi-Fi encryption type could not be verified",
                detail = "The system did not expose the current Wi-Fi security mode.",
                remediation = "Confirm in Wi-Fi settings that your network uses WPA2 or WPA3.",
                action = FindingAction.OPEN_NETWORK_SETTINGS
            )
        return when (wifiInfo.currentSecurityType) {
            WifiInfo.SECURITY_TYPE_OPEN -> SecurityFinding(
                id = "wifi_open",
                severity = Severity.HIGH,
                title = "Connected to an open (unencrypted) Wi-Fi network",
                detail = "Traffic on open Wi-Fi can be observed or tampered with by nearby attackers.",
                remediation = "Switch to mobile data or enable a trusted VPN before logging into banking apps.",
                action = FindingAction.OPEN_NETWORK_SETTINGS
            )
            WifiInfo.SECURITY_TYPE_WEP -> SecurityFinding(
                id = "wifi_wep",
                severity = Severity.HIGH,
                title = "Connected to a legacy WEP Wi-Fi network",
                detail = "WEP encryption is broken and can be cracked within minutes.",
                remediation = "Disconnect and use WPA2/WPA3 Wi-Fi, mobile data, or a trusted VPN.",
                action = FindingAction.OPEN_NETWORK_SETTINGS
            )
            WifiInfo.SECURITY_TYPE_UNKNOWN -> SecurityFinding(
                id = "wifi_unknown",
                severity = Severity.LOW,
                title = "Wi-Fi encryption type unknown",
                detail = "Could not verify the encryption standard for this Wi-Fi connection.",
                remediation = "Check Wi-Fi details to ensure it uses WPA2 or WPA3.",
                action = FindingAction.OPEN_NETWORK_SETTINGS
            )
            else -> null
        }
    }

    private fun vpnFinding(caps: NetworkCapabilities): SecurityFinding? {
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return null
        return SecurityFinding(
            id = "wifi_no_vpn",
            severity = Severity.LOW,
            title = "No active VPN on this Wi-Fi network",
            detail = "On shared or public Wi-Fi, the network operator can see which domains you contact.",
            remediation = "Use a trusted VPN when connected to public or unfamiliar Wi-Fi.",
            action = FindingAction.OPEN_NETWORK_SETTINGS
        )
    }

    private fun privateDnsFinding(cm: ConnectivityManager, network: Network): SecurityFinding? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        val lp = cm.getLinkProperties(network) ?: return null
        if (!lp.privateDnsServerName.isNullOrEmpty()) return null
        val isOff = !lp.isPrivateDnsActive
        return SecurityFinding(
            id = if (isOff) "dns_off" else "dns_not_strict",
            severity = if (isOff) Severity.MEDIUM else Severity.LOW,
            title = if (isOff) "Private DNS is turned off" else "Private DNS is not in strict mode",
            detail = "Unencrypted or fallback DNS queries can be observed or spoofed on untrusted networks.",
            remediation = "Open Settings > Network & internet > Private DNS and set a trusted provider.",
            action = FindingAction.OPEN_NETWORK_SETTINGS
        )
    }
}

private object AppTrustChecks {
    private data class PermSpec(val permission: String, val severity: Severity, val label: String, val why: String)

    private val RUNTIME_PERMISSIONS = listOf(
        PermSpec(Manifest.permission.READ_SMS, Severity.HIGH, "read your text messages", "Can read one-time passcodes (OTPs) and bank SMS alerts."),
        PermSpec(Manifest.permission.RECEIVE_SMS, Severity.HIGH, "intercept incoming SMS", "Can capture incoming verification codes as they arrive."),
        PermSpec(Manifest.permission.BLUETOOTH_SCAN, Severity.MEDIUM, "scan nearby Bluetooth devices", "Can discover Bluetooth accessories around you."),
        PermSpec(Manifest.permission.BLUETOOTH_CONNECT, Severity.MEDIUM, "connect to paired Bluetooth devices", "Can interact with paired Bluetooth devices."),
        PermSpec(Manifest.permission.NEARBY_WIFI_DEVICES, Severity.MEDIUM, "scan nearby Wi-Fi devices", "Can enumerate nearby Wi-Fi networks."),
        PermSpec(Manifest.permission.READ_CONTACTS, Severity.LOW, "read your contacts", "Allows access to your address book."),
        PermSpec(Manifest.permission.CALL_PHONE, Severity.LOW, "place phone calls directly", "Can initiate calls without the dialer confirmation screen.")
    )

    private val DECLARED_APPOP = listOf(
        PermSpec(Manifest.permission.SYSTEM_ALERT_WINDOW, Severity.MEDIUM, "draw overlays on top of other apps", "If granted in Special app access, overlay windows can obscure login screens or trick taps."),
        PermSpec(Manifest.permission.REQUEST_INSTALL_PACKAGES, Severity.LOW, "request installation of other apps", "If granted 'Install unknown apps', this app can prompt to install additional APKs.")
    )

    private val TRUSTED_STORES = setOf(
        "com.android.vending",
        "com.sec.android.app.samsungapps",
        "com.huawei.appmarket",
        "com.xiaomi.mipicks",
        "com.oppo.market",
        "com.heytap.market",
        "com.vivo.appstore",
        "com.bbk.appstore",
        "com.transsnet.store",
        "org.fdroid.fdroid",
        "org.fdroid.fdroid.privileged"
    )

    fun audit(context: Context): List<SecurityFinding> {
        val pm = context.packageManager
        val thirdParty = installedThirdParty(pm, context.packageName)
        return buildList {
            addAll(accessibilityFindings(context, pm))
            addAll(deviceAdminFindings(context, pm))
            addAll(runtimePermissionFindings(pm, thirdParty))
            addAll(declaredCapabilityFindings(pm, thirdParty))
            addAll(sideloadFindings(pm, thirdParty))
        }
    }

    private fun accessibilityFindings(context: Context, pm: PackageManager): List<SecurityFinding> {
        val am = context.getSystemService(AccessibilityManager::class.java) ?: return emptyList()
        val offenders = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .mapNotNull { it.resolveInfo?.serviceInfo?.packageName }
            .filter { it != context.packageName && !isSystem(pm, it) }
            .distinct()
            .map { toFlaggedApp(pm, it) }
        if (offenders.isEmpty()) return emptyList()
        return listOf(
            SecurityFinding(
                id = "acc_active",
                severity = Severity.CRITICAL,
                title = "${offenders.size} app(s) have active Accessibility access",
                detail = "Active accessibility services can read screen content, capture passcodes, and tap buttons automatically.",
                remediation = "Open Settings > Accessibility and turn off any service you do not recognise.",
                flaggedApps = offenders,
                action = FindingAction.OPEN_ACCESSIBILITY_SETTINGS
            )
        )
    }

    private fun deviceAdminFindings(context: Context, pm: PackageManager): List<SecurityFinding> {
        val dpm = context.getSystemService(DevicePolicyManager::class.java) ?: return emptyList()
        val offenders = dpm.activeAdmins.orEmpty()
            .map { it.packageName }
            .filter { it != context.packageName && !isSystem(pm, it) }
            .distinct()
            .map { toFlaggedApp(pm, it) }
        if (offenders.isEmpty()) return emptyList()
        return listOf(
            SecurityFinding(
                id = "device_admin",
                severity = Severity.MEDIUM,
                title = "${offenders.size} app(s) have Device Admin rights",
                detail = "Device admin apps can lock the screen, enforce PIN rules, or resist uninstallation.",
                remediation = "Open Device admin apps in Security settings and deactivate anything unexpected.",
                flaggedApps = offenders,
                action = FindingAction.OPEN_SECURITY_SETTINGS
            )
        )
    }

    private fun runtimePermissionFindings(pm: PackageManager, thirdParty: List<PackageInfo>): List<SecurityFinding> {
        if (thirdParty.isEmpty()) return emptyList()
        return RUNTIME_PERMISSIONS.mapNotNull { spec ->
            val offenders = thirdParty.filter { pkg ->
                pkg.requestedPermissions?.contains(spec.permission) == true &&
                    pm.checkPermission(spec.permission, pkg.packageName) == PackageManager.PERMISSION_GRANTED
            }.map { toFlaggedApp(pm, it.packageName, it.applicationInfo) }
            if (offenders.isEmpty()) return@mapNotNull null
            SecurityFinding(
                id = "perm_${spec.permission.substringAfterLast('.')}",
                severity = spec.severity,
                title = "${offenders.size} app(s) granted permission to ${spec.label}",
                detail = spec.why,
                remediation = "Tap an app below to review or revoke this permission if it does not need it.",
                flaggedApps = offenders
            )
        }
    }

    private fun declaredCapabilityFindings(pm: PackageManager, thirdParty: List<PackageInfo>): List<SecurityFinding> {
        if (thirdParty.isEmpty()) return emptyList()
        return DECLARED_APPOP.mapNotNull { spec ->
            val apps = thirdParty.filter { pkg -> pkg.requestedPermissions?.contains(spec.permission) == true }
                .map { toFlaggedApp(pm, it.packageName, it.applicationInfo) }
            if (apps.isEmpty()) return@mapNotNull null
            SecurityFinding(
                id = "cap_${spec.permission.substringAfterLast('.')}",
                severity = spec.severity,
                title = "${apps.size} app(s) declare capability to ${spec.label}",
                detail = spec.why,
                remediation = "Check Special app access in App info for any app you do not trust.",
                flaggedApps = apps
            )
        }
    }

    private fun sideloadFindings(pm: PackageManager, thirdParty: List<PackageInfo>): List<SecurityFinding> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || thirdParty.isEmpty()) return emptyList()
        val outside = thirdParty.mapNotNull { pkg ->
            val src = runCatching { pm.getInstallSourceInfo(pkg.packageName) }.getOrNull()
                ?: return@mapNotNull toFlaggedApp(pm, pkg.packageName, pkg.applicationInfo)
            val initiator = src.initiatingPackageName
            val fromTrusted = initiator != null && initiator in TRUSTED_STORES
            val declaredStore = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                src.packageSource == PackageInstaller.PACKAGE_SOURCE_STORE
            } else true
            if (fromTrusted && declaredStore) null else toFlaggedApp(pm, pkg.packageName, pkg.applicationInfo)
        }
        if (outside.isEmpty()) return emptyList()
        return listOf(
            SecurityFinding(
                id = "outside_store",
                severity = Severity.LOW,
                title = "${outside.size} app(s) installed outside recognised app stores",
                detail = "These apps were sideloaded via a browser, file manager, ADB, or an unrecognised installer.",
                remediation = "Verify you intentionally installed each app below and uninstall anything unfamiliar.",
                flaggedApps = outside
            )
        )
    }

    private fun installedThirdParty(pm: PackageManager, ownPackage: String): List<PackageInfo> = runCatching {
        val flags = PackageManager.GET_PERMISSIONS
        val pkgs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getInstalledPackages(flags)
        }
        pkgs.filter { it.packageName != ownPackage && (it.applicationInfo?.flags?.and(ApplicationInfo.FLAG_SYSTEM) ?: 0) == 0 }
    }.getOrElse { emptyList() }

    private fun isSystem(pm: PackageManager, packageName: String): Boolean = runCatching {
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getApplicationInfo(packageName, 0)
        }
        (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
    }.getOrDefault(true)

    private fun toFlaggedApp(pm: PackageManager, packageName: String, cached: ApplicationInfo? = null): FlaggedApp {
        val label = runCatching {
            val info = cached ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(packageName, 0)
            }
            pm.getApplicationLabel(info).toString()
        }.getOrDefault(packageName)
        return FlaggedApp(packageName, label)
    }
}

private object DeviceIntegrityChecks {
    private val ROOT_PATHS = listOf(
        "/system/app/Superuser.apk", "/system/bin/su", "/system/xbin/su", "/sbin/su",
        "/data/local/su", "/data/local/bin/su", "/data/local/xbin/su", "/su/bin/su",
        "/system/xbin/magisk", "/debug_ramdisk/magisk"
    )

    fun audit(context: Context): List<SecurityFinding> = buildList {
        val resolver = context.contentResolver
        if (Settings.Global.getInt(resolver, Settings.Global.ADB_ENABLED, 0) == 1) {
            add(
                SecurityFinding(
                    id = "adb_enabled",
                    severity = Severity.MEDIUM,
                    title = "USB debugging (ADB) is enabled",
                    detail = "A connected computer with USB debugging access can inspect app data or install packages.",
                    remediation = "Disable USB debugging in Developer options when not actively developing.",
                    action = FindingAction.OPEN_DEVELOPER_SETTINGS
                )
            )
        }
        if (Settings.Global.getInt(resolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1) {
            add(
                SecurityFinding(
                    id = "dev_options",
                    severity = Severity.LOW,
                    title = "Developer options are enabled",
                    detail = "Exposes advanced system debugging controls.",
                    remediation = "Turn off Developer options if you do not need them.",
                    action = FindingAction.OPEN_DEVELOPER_SETTINGS
                )
            )
        }
        if (ROOT_PATHS.any { File(it).exists() } || Build.TAGS?.contains("test-keys") == true) {
            add(
                SecurityFinding(
                    id = "rooted",
                    severity = Severity.MEDIUM,
                    title = "Indicators of root or test-keys build found",
                    detail = "Root access weakens Android app sandboxing. Note: root-hiding tools can conceal root from basic checks.",
                    remediation = "Avoid running sensitive banking apps on a rooted device."
                )
            )
        }
    }
}

object DiagnosticExporter {
    fun buildForDevice(context: Context, report: SecurityReport): String {
        val appVersion = runCatching {
            val pm = context.packageManager
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, 0)
            }
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
            "${info.versionName ?: "1.0"} ($code)"
        }.getOrDefault("unknown")

        return buildString {
            appendLine("TeamBeast Guard Field-Test Summary (Redacted)")
            appendLine("=============================================")
            appendLine("App: $appVersion")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Android: ${Build.VERSION.RELEASE ?: "unknown"} (API ${Build.VERSION.SDK_INT})")
            appendLine("Score: ${report.score}/100 (${report.level.name})")
            appendLine()
            if (report.findings.isEmpty()) {
                appendLine("Findings: None")
            } else {
                appendLine("Findings (${report.findings.size}):")
                report.findings.forEach { f ->
                    val suffix = when {
                        f.flaggedApps.isNotEmpty() -> " [apps=${f.flaggedApps.size}]"
                        f.notes.isNotEmpty() -> " [items=${f.notes.size}]"
                        else -> ""
                    }
                    appendLine("- [${f.severity.name}] ${f.id}$suffix: ${f.title}")
                }
            }
            appendLine()
            append("Note: App names and device MAC addresses were omitted for privacy.")
        }
    }
}
