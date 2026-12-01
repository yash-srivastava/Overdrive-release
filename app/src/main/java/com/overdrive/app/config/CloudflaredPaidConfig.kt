package com.overdrive.app.config

import android.content.Context
import androidx.fragment.app.FragmentActivity
import android.view.LayoutInflater
import android.widget.EditText
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial
import com.overdrive.app.R
import com.overdrive.app.byd.cloud.crypto.CredentialCipher
import com.overdrive.app.ui.model.DaemonType
import com.overdrive.app.ui.viewmodel.DaemonsViewModel
import org.json.JSONObject

/**
 * Manages Cloudflared Paid configuration and provides a setup dialog.
 * Kept in a separate file for easy maintenance/portability.
 * Uses UnifiedConfigManager for cross-process state sync.
 *
 * The tunnel token is a Cloudflare account credential. It is persisted
 * ENCRYPTED via CredentialCipher (mirrors BydCloudConfig / NavMapConfig) —
 * never plaintext — because the unified config lives in world-readable
 * /data/local/tmp/overdrive_config.json. getToken() decrypts on read;
 * legacy plaintext values decrypt as-is (CredentialCipher no-ops without
 * the ENC: marker), so an upgrade does not lose an existing token.
 */
object CloudflaredPaidConfig {

    /** Legitimate cloudflared connector tokens are base64(JSON) — the standard
     *  base64 alphabet (incl. '+' and '/') plus '=' padding, and we also allow
     *  base64url ('-'/'_') and '.' defensively. None of these are shell
     *  metacharacters inside single quotes, so validating on save guarantees a
     *  token can never break out of the single-quoted `sh -c '...'` launch
     *  context (the real goal). Quotes/spaces/backticks/etc. are rejected. */
    private val TOKEN_CHARSET = Regex("^[A-Za-z0-9+/._=-]+$")

    /** Generous bound for a connector token (they are a few hundred characters). */
    const val MAX_TOKEN_LENGTH = 4096

    /** Outcome of [save]; shared by the in-car dialog and the web API (#1670). */
    enum class SaveResult { SAVED, TOKEN_REQUIRED, TOKEN_INVALID, ENCRYPT_FAILED, SAVE_FAILED }

    /** Tokens copied from a terminal or wrapped text carry whitespace; it is never part of one. */
    @JvmStatic
    fun normalizeToken(raw: String?): String = raw?.replace("\\s".toRegex(), "") ?: ""

    /** Null when [token] may be stored with [paid]; otherwise why not. */
    @JvmStatic
    fun validate(paid: Boolean, token: String): SaveResult? = when {
        paid && token.isEmpty() -> SaveResult.TOKEN_REQUIRED
        token.isNotEmpty() && (token.length > MAX_TOKEN_LENGTH || !TOKEN_CHARSET.matches(token)) ->
            SaveResult.TOKEN_INVALID
        else -> null
    }

    /**
     * Validates, encrypts and persists the Cloudflared settings. [rawToken] null keeps the stored
     * token (the web form is write-only and doesn't send it back); "" clears it. The token is never
     * logged or returned. Blocking (config IPC from the app process): call off the main thread.
     */
    @JvmStatic
    fun save(paid: Boolean, rawToken: String?): SaveResult {
        val token = if (rawToken == null) getToken() else normalizeToken(rawToken)
        validate(paid, token)?.let { return it }
        // Encrypt before persisting; fail-open guard never writes plaintext.
        val encrypted = CredentialCipher.encrypt(token)
        if (token.isNotEmpty() && !CredentialCipher.isEncrypted(encrypted)) return SaveResult.ENCRYPT_FAILED
        val newConfig = JSONObject()
        newConfig.put("isPaid", paid)
        newConfig.put("token", encrypted)
        return if (UnifiedConfigManager.setCloudflared(newConfig)) SaveResult.SAVED else SaveResult.SAVE_FAILED
    }

    @JvmStatic
    fun isPaidVersion(): Boolean {
        return UnifiedConfigManager.getCloudflared().optBoolean("isPaid", false)
    }

    @JvmStatic
    fun getToken(): String {
        // Stored encrypted; decrypt() returns "" on a tampered/undecryptable
        // value and returns legacy plaintext untouched.
        val stored = UnifiedConfigManager.getCloudflared().optString("token", "")
        return CredentialCipher.decrypt(stored)
    }

    /**
     * Build the command line arguments for cloudflared based on current configuration.
     * Can be called from any process (app or daemon).
     */
    @JvmStatic
    fun getArgs(): String {
        // Ensure fresh read if in daemon process. App process also calls
        // forceReload before launch to ensure it picks up the latest settings
        // saved via IPC to the daemon.
        UnifiedConfigManager.forceReload()
        val isPaid = UnifiedConfigManager.getCloudflared().optBoolean("isPaid", false)
        val token = getToken()

        return if (isPaid && token.isNotEmpty()) {
            // Paid named tunnel. Keep the same resilience flags as the free
            // path so a paid tunnel survives the ~24s ACC-OFF data-interface
            // blackout instead of panicking/restarting faster.
            "tunnel --protocol http2 --no-autoupdate --retries $RECONNECT_BACKOFF_CAP_EXPONENT --grace-period 45s run --token $token"
        } else {
            "tunnel --url http://127.0.0.1:8080 --edge-ip-version 4 --protocol http2 --no-autoupdate --retries $RECONNECT_BACKOFF_CAP_EXPONENT --grace-period 45s"
        }
    }

    /**
     * cloudflared's `--retries`: it reconnects forever and this only caps the backoff at 2^N × base
     * (1 s per connection, 10 s for the supervisor restart, which logs nothing while it waits).
     */
    const val RECONNECT_BACKOFF_CAP_EXPONENT = 5

    @JvmStatic
    fun isConfigured(): Boolean {
        return !isPaidVersion() || getToken().isNotEmpty()
    }

    /**
     * Build the shell command to extract the tunnel URL from the log.
     */
    @JvmStatic
    fun getUrlExtractionCommand(logPath: String): String {
        return if (isPaidVersion() && getToken().isNotEmpty()) {
            "cat $logPath 2>/dev/null | grep -iE 'ingress|hostname'"
        } else {
            "cat $logPath 2>/dev/null"
        }
    }

    /**
     * Parse the tunnel URL from the log content.
     */
    @JvmStatic
    fun parseUrl(logContent: String): String? {
        return if (isPaidVersion() && getToken().isNotEmpty()) {
            // Match a host-like FQDN on an ingress/hostname line, excluding the
            // local origin. Anchored on a real label.tld shape to avoid matching
            // version strings / timestamps in the connector log.
            val cfUrlPattern = Regex("\\b(?!127\\.0\\.0\\.1)[a-zA-Z0-9-]+(?:\\.[a-zA-Z0-9-]+)+\\.[a-zA-Z]{2,}\\b")
            val match = cfUrlPattern.find(logContent)
            if (match != null) "https://" + match.value else null
        } else {
            val cfUrlPattern = Regex("https://([a-z0-9]+-[a-z0-9-]+)\\.trycloudflare\\.com")
            cfUrlPattern.find(logContent)?.value
        }
    }

    /**
     * Build the command for grep -o (used in getTunnelUrl).
     */
    @JvmStatic
    fun getGrepUrlCommand(logPath: String): String {
        return if (isPaidVersion() && getToken().isNotEmpty()) {
            // For paid version, hostnames appear on 'ingress'/'hostname' lines.
            "grep -iE 'ingress|hostname' $logPath 2>/dev/null | grep -oE '[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}' | grep -vE '127\\.0\\.0\\.1' | head -1"
        } else {
            "grep -o 'https://[a-z0-9-]*\\.trycloudflare\\.com' $logPath 2>/dev/null | grep -v 'api\\.' | head -1"
        }
    }

    /**
     * Show the Cloudflared settings dialog.
     */
    fun showSettingsDialog(context: Context, daemonsViewModel: DaemonsViewModel) {
        val activity = context as? FragmentActivity
        val inflater = LayoutInflater.from(context)
        val dialogView = inflater.inflate(R.layout.dialog_cloudflared_settings, null)

        val swPaid = dialogView.findViewById<SwitchMaterial>(R.id.swCloudflarePaid)
        val tilToken = dialogView.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.tilCloudflareToken)
        val etToken = dialogView.findViewById<EditText>(R.id.etCloudflareToken)

        // Ensure we have latest data
        UnifiedConfigManager.forceReload()
        val currentIsPaid = isPaidVersion()
        val currentToken = getToken()

        swPaid.isChecked = currentIsPaid
        etToken.setText(currentToken)

        // Initial state
        tilToken.isEnabled = currentIsPaid

        swPaid.setOnCheckedChangeListener { _, isChecked ->
            tilToken.isEnabled = isChecked
        }

        MaterialAlertDialogBuilder(context, R.style.Theme_Overdrive_M3_Dialog)
            .setTitle(context.getString(R.string.dialog_cloudflared_settings_title))
            .setMessage(context.getString(R.string.dialog_cloudflared_settings_message))
            .setView(dialogView)
            .setPositiveButton(context.getString(R.string.dialog_save)) { _, _ ->
                val paid = swPaid.isChecked
                // Whitespace is stripped (it would break the newline-delimited IPC);
                // quotes/shell metacharacters are refused so a token can never
                // escape the single-quoted sh -c launch context.
                val token = normalizeToken(etToken.text?.toString())

                when (validate(paid, token)) {
                    SaveResult.TOKEN_REQUIRED -> Toast.makeText(context, context.getString(R.string.toast_cloudflared_token_cannot_be_empty), Toast.LENGTH_SHORT).show()
                    SaveResult.TOKEN_INVALID -> Toast.makeText(context, context.getString(R.string.toast_cloudflared_token_invalid), Toast.LENGTH_LONG).show()
                    else -> {
                    // Save to unified config (atomic write via daemon IPC if called from app)
                    Thread {
                        val result = save(paid, token)
                        val success = result == SaveResult.SAVED

                        activity?.runOnUiThread {
                            when (result) {
                                SaveResult.SAVED -> Toast.makeText(context, context.getString(R.string.toast_cloudflared_saved_settings), Toast.LENGTH_SHORT).show()
                                SaveResult.ENCRYPT_FAILED -> Toast.makeText(context, context.getString(R.string.toast_cloudflared_encrypt_failed), Toast.LENGTH_LONG).show()
                                else -> Toast.makeText(context, context.getString(R.string.toast_cloudflared_save_failed), Toast.LENGTH_LONG).show()
                            }
                        }

                        if (success) {
                            // Allow write to settle
                            Thread.sleep(200)
                            // New settings deserve a prompt retry, not the failure backoff.
                            com.overdrive.app.launcher.TunnelLauncher.resetAutoStartBackoff()

                            // RESTART tunnel if it was running to apply changes immediately
                            daemonsViewModel.getState(DaemonType.CLOUDFLARED_TUNNEL)?.let { state ->
                                if (state.status == com.overdrive.app.ui.model.DaemonStatus.RUNNING ||
                                    state.status == com.overdrive.app.ui.model.DaemonStatus.STARTING) {
                                    // Stop then start to force new URL extraction
                                    daemonsViewModel.stopDaemon(DaemonType.CLOUDFLARED_TUNNEL)
                                    Thread.sleep(500)
                                    daemonsViewModel.startDaemon(DaemonType.CLOUDFLARED_TUNNEL)
                                } else {
                                    daemonsViewModel.refreshDaemonStatus(DaemonType.CLOUDFLARED_TUNNEL)
                                }
                            } ?: daemonsViewModel.refreshDaemonStatus(DaemonType.CLOUDFLARED_TUNNEL)
                        }
                    }.start()
                    }
                }
            }
            .setNegativeButton(context.getString(R.string.action_cancel), null)
            .show()
    }
}
