package com.redmola.calchider

import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import com.redmola.calchider.calc.CalculatorEngine
import com.redmola.calchider.data.PinManager
import com.redmola.calchider.databinding.ActivityCalculatorBinding
import com.redmola.calchider.security.VaultSession
import com.redmola.calchider.util.BiometricHelper
import com.redmola.calchider.util.MediaSniffer
import com.redmola.calchider.vault.PendingShare
import com.redmola.calchider.vault.VaultActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.util.Locale

class CalculatorActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCalculatorBinding
    private lateinit var pinManager: PinManager

    private var input = ""
    private var topText = ""
    private var justEvaluated = false
    private var hasError = false
    private var verifyingPin = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCalculatorBinding.inflate(layoutInflater)
        setContentView(binding.root)
        pinManager = PinManager(this)
        bindKeys()
        render()
        binding.displayView.setOnLongClickListener {
            showHistory()
            true
        }
        handleShareIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    /**
     * Photos/videos shared from the gallery with ACTION_SEND / ACTION_SEND_MULTIPLE are kept
     * as pending media and imported as soon as the vault is unlocked. While the vault is
     * locked the screen stays a plain calculator.
     */
    private fun handleShareIntent(source: Intent) {
        val shared = extractSharedUris(source)
        if (shared.isEmpty()) return
        // Replace the intent so a configuration change or recreation does not add them twice.
        setIntent(Intent(this, CalculatorActivity::class.java))
        PendingShare.addAll(shared)
        if (VaultSession.isUnlocked) {
            startActivity(Intent(this, VaultActivity::class.java))
        }
    }

    private fun extractSharedUris(source: Intent): List<Uri> {
        val action = source.action ?: return emptyList()
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return emptyList()
        val candidates = LinkedHashSet<Uri>()
        if (action == Intent.ACTION_SEND) {
            IntentCompat.getParcelableExtra(source, Intent.EXTRA_STREAM, Uri::class.java)
                ?.let { candidates.add(it) }
        } else {
            IntentCompat.getParcelableArrayListExtra(source, Intent.EXTRA_STREAM, Uri::class.java)
                ?.filterNotNull()
                ?.let { candidates.addAll(it) }
        }
        // Some apps put the shared files only in ClipData.
        if (candidates.isEmpty()) {
            val clip = source.clipData
            if (clip != null) {
                for (index in 0 until clip.itemCount) {
                    clip.getItemAt(index)?.uri?.let { candidates.add(it) }
                }
            }
        }
        return candidates.filter { uri -> isShareableMedia(uri) }
    }

    private fun isShareableMedia(uri: Uri): Boolean {
        val declared = runCatching { contentResolver.getType(uri) }
            .getOrNull()?.trim()?.lowercase(Locale.US)
        if (declared != null && declared.isNotEmpty() && !MediaSniffer.isGenericMime(declared)) {
            return declared.startsWith("image/") || declared.startsWith("video/")
        }
        // Unknown type (for example a gallery sending */*): look at the first bytes.
        val sniffed = runCatching {
            contentResolver.openInputStream(uri)?.use { input -> MediaSniffer.sniffStream(input) }
        }.getOrNull()
        return sniffed != null && (sniffed.startsWith("image/") || sniffed.startsWith("video/"))
    }

    override fun onResume() {
        super.onResume()
        if (!VaultSession.isUnlocked) {
            input = ""
            topText = ""
            justEvaluated = false
            hasError = false
            render()
        }
    }

    private fun bindKeys() {
        val digitKeys = mapOf(
            binding.btn0 to "0", binding.btn1 to "1", binding.btn2 to "2", binding.btn3 to "3",
            binding.btn4 to "4", binding.btn5 to "5", binding.btn6 to "6", binding.btn7 to "7",
            binding.btn8 to "8", binding.btn9 to "9", binding.btnDot to "."
        )
        digitKeys.forEach { (button, token) -> button.setOnClickListener { onDigit(token) } }
        binding.btnAdd.setOnClickListener { onOperator("+") }
        binding.btnSubtract.setOnClickListener { onOperator("-") }
        binding.btnMultiply.setOnClickListener { onOperator("×") }
        binding.btnDivide.setOnClickListener { onOperator("÷") }
        binding.btnPercent.setOnClickListener { onPercent() }
        binding.btnSign.setOnClickListener { onSign() }
        binding.btnClear.setOnClickListener { onClear() }
        binding.btnBackspace.setOnClickListener { onBackspace() }
        binding.btnEquals.setOnClickListener { onEquals() }
        binding.btnEquals.setOnLongClickListener { onEqualsLongClick() }
    }

    private fun onDigit(token: String) {
        if (verifyingPin) return
        if (justEvaluated) {
            input = ""
            topText = ""
            justEvaluated = false
            hasError = false
        }
        if (input.endsWith("%")) return
        val operatorIndex = input.indexOfLast { it in OPERATORS }
        val lastNumber = if (operatorIndex >= 0) input.substring(operatorIndex + 1) else input
        if (token == ".") {
            if (lastNumber.contains('.')) return
            if (input.isEmpty() || input.last() in OPERATORS) input += "0." else input += "."
        } else {
            if (lastNumber.length >= MAX_NUMBER_LENGTH) return
            if (lastNumber == "0") {
                input = input.dropLast(1) + token
            } else {
                input += token
            }
        }
        updatePreview()
        render()
    }

    private fun onOperator(operator: String) {
        if (verifyingPin || hasError || input.isEmpty()) return
        justEvaluated = false
        while (input.isNotEmpty() && input.last() in OPERATORS) input = input.dropLast(1)
        if (input.isEmpty()) {
            render()
            return
        }
        if (input.endsWith(".")) input = input.dropLast(1)
        input += operator
        topText = ""
        render()
    }

    private fun onPercent() {
        if (verifyingPin || hasError || input.isEmpty() || input.endsWith("%")) return
        val last = input.last()
        if (last.isDigit() || last == '.') {
            if (justEvaluated) justEvaluated = false
            if (last == '.') input = input.dropLast(1)
            input += "%"
            updatePreview()
            render()
        }
    }

    private fun onSign() {
        if (verifyingPin || hasError || input.isEmpty()) return
        if (justEvaluated) {
            input = if (input.startsWith("-")) input.drop(1) else "-$input"
            topText = ""
            render()
            return
        }
        var start = input.length
        while (start > 0 && (input[start - 1].isDigit() || input[start - 1] == '.')) start--
        if (start == input.length) return
        val before = input.substring(0, start)
        val number = input.substring(start)
        input = if (before.endsWith("-") && (before.length == 1 || before[before.length - 2] in OPERATORS)) {
            before.dropLast(1) + number
        } else {
            before + "-" + number
        }
        updatePreview()
        render()
    }

    private fun onClear() {
        if (verifyingPin) return
        input = ""
        topText = ""
        justEvaluated = false
        hasError = false
        render()
    }

    private fun onBackspace() {
        if (verifyingPin) return
        if (justEvaluated || hasError) {
            input = ""
            topText = ""
            justEvaluated = false
            hasError = false
            render()
            return
        }
        if (input.isNotEmpty()) {
            input = input.dropLast(1)
            updatePreview()
            render()
        }
    }

    private fun onEquals() {
        if (verifyingPin || hasError || input.isEmpty()) return
        val expression = input
        val isPinCandidate = expression.length in PinManager.MIN_LENGTH..PinManager.MAX_LENGTH &&
            expression.all { it.isDigit() }
        if (isPinCandidate) {
            if (pinManager.isDefaultPinInUse()) {
                // No custom PIN yet: only the default PIN (or a decoy PIN) opens a vault.
                if (pinManager.verifySlot(expression) != null) {
                    pinManager.resetFailures()
                    openVault(pinManager.verifySlot(expression) ?: VaultSession.SLOT_MAIN)
                    return
                }
                calculate(expression)
                return
            }
            if (!pinManager.couldBePin(expression)) {
                calculate(expression)
                return
            }
            if (pinManager.remainingLockoutMillis() > 0) {
                // Too many wrong PINs: behave like a normal calculator until the delay is over.
                calculate(expression)
                return
            }
            verifyingPin = true
            lifecycleScope.launch {
                val slot = withContext(Dispatchers.Default) { pinManager.verifySlot(expression) }
                verifyingPin = false
                if (slot != null) {
                    pinManager.resetFailures()
                    openVault(slot)
                } else {
                    pinManager.recordFailure()
                    calculate(expression)
                }
            }
            return
        }
        calculate(expression)
    }

    /** Long-press on "=" with an empty display opens the biometric prompt when enabled. */
    private fun onEqualsLongClick(): Boolean {
        if (input.isNotEmpty() || VaultSession.isUnlocked || !pinManager.isBiometricEnabled()) return false
        if (!BiometricHelper.isAvailable(this)) return false
        BiometricHelper.show(
            this,
            onSuccess = {
                pinManager.resetFailures()
                if (!isFinishing && !isDestroyed) openVault(VaultSession.SLOT_MAIN)
            },
            onError = { }
        )
        return true
    }

    private fun calculate(expression: String) {
        topText = "$expression ="
        val formatted = runCatching { CalculatorEngine.format(CalculatorEngine.evaluate(expression)) }
            .getOrDefault(CalculatorEngine.ERROR)
        if (formatted == CalculatorEngine.ERROR) {
            input = ""
            hasError = true
        } else {
            input = formatted
            hasError = false
            addHistory("$expression = $formatted")
        }
        justEvaluated = true
        render()
    }

    /** Long-press on the display opens the calculator history (kept as a cover feature). */
    private fun addHistory(entry: String) {
        val prefs = historyPrefs()
        val list = loadHistory(prefs)
        list.add(0, entry)
        while (list.size > MAX_HISTORY) list.removeAt(list.size - 1)
        val array = JSONArray()
        list.forEach { array.put(it) }
        prefs.edit().putString(KEY_HISTORY, array.toString()).apply()
    }

    private fun historyPrefs(): SharedPreferences = getSharedPreferences(PREFS_HISTORY, MODE_PRIVATE)

    private fun loadHistory(prefs: SharedPreferences = historyPrefs()): ArrayList<String> {
        val result = ArrayList<String>()
        runCatching {
            val array = JSONArray(prefs.getString(KEY_HISTORY, "[]"))
            for (index in 0 until array.length()) result.add(array.getString(index))
        }
        return result
    }

    private fun showHistory() {
        if (verifyingPin) return
        val history = loadHistory()
        if (history.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle(R.string.calc_history_title)
                .setMessage(R.string.calc_history_empty)
                .setPositiveButton(R.string.confirm, null)
                .show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.calc_history_title)
            .setItems(history.toTypedArray()) { _, which ->
                val result = history[which].substringAfterLast("= ").trim()
                if (result.isNotEmpty()) {
                    input = result
                    topText = ""
                    justEvaluated = true
                    hasError = false
                    render()
                }
            }
            .setNeutralButton(R.string.calc_history_clear) { _, _ ->
                historyPrefs().edit().remove(KEY_HISTORY).apply()
            }
            .setNegativeButton(R.string.confirm, null)
            .show()
    }

    private fun openVault(slot: String) {
        VaultSession.unlock(slot)
        input = ""
        topText = ""
        justEvaluated = false
        hasError = false
        render()
        startActivity(Intent(this, VaultActivity::class.java))
    }

    private fun updatePreview() {
        val hasOperator = input.drop(1).any { it in OPERATORS || it == '%' }
        topText = if (hasOperator) {
            runCatching {
                val value = CalculatorEngine.evaluate(input)
                val formatted = CalculatorEngine.format(value)
                if (formatted == CalculatorEngine.ERROR) "= ${getString(R.string.calc_error)}" else "= $formatted"
            }.getOrDefault("")
        } else {
            ""
        }
    }

    private fun render() {
        binding.expressionView.text = topText
        binding.displayView.text = when {
            hasError -> getString(R.string.calc_error)
            input.isEmpty() -> "0"
            else -> input
        }
    }

    companion object {
        private const val OPERATORS = "+-×÷"
        private const val MAX_NUMBER_LENGTH = 15
        private const val PREFS_HISTORY = "calc_history"
        private const val KEY_HISTORY = "entries"
        private const val MAX_HISTORY = 20
    }
}
