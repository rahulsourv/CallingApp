package com.callingapp.ui

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.callingapp.App
import com.callingapp.R
import com.callingapp.data.Api
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseException
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.PhoneAuthCredential
import com.google.firebase.auth.PhoneAuthOptions
import com.google.firebase.auth.PhoneAuthProvider
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Phone-number sign-in: number → 6-digit SMS code → your name.
 * SMS goes through Firebase Phone Auth when the app has a Firebase config; the server then
 * checks Firebase's ID token. Without Firebase it falls back to the server's dev OTP mode.
 */
class LoginActivity : Activity() {

    private val app = App.I
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var root: ScrollView

    private var phone = ""
    private var useFirebase = false
    private var verificationId: String? = null
    private var resendToken: PhoneAuthProvider.ForceResendingToken? = null
    private var busy = false

    // Firebase phone auth needs a Firebase config in the build and Google Play services on the phone.
    private val firebaseReady by lazy {
        FirebaseApp.getApps(this).isNotEmpty() &&
            GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(this) == ConnectionResult.SUCCESS
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        root = ScrollView(this).apply { wallpaper(); isFillViewport = true }
        applyInsets(root)
        setContentView(root)
        when {
            app.repo.needsProfile || intent.getBooleanExtra("editName", false) -> showName()
            app.repo.loggedIn -> goHome()
            else -> showPhone()
        }
    }

    // ---------------------------------------------------------------- screens

    /** A screen: optional chevron back at the top, then content; every screen builds in like a timeline. */
    private fun page(back: (() -> Unit)? = null): LinearLayout = vbox().apply {
        setPadding(dp(22), dp(8), dp(22), dp(20))
        root.removeAllViews(); root.addView(this)
        addView(if (back != null) backChevron { back() } else View(this@LoginActivity), lp(dp(44), dp(44)).apply { leftMargin = -dp(8) })
        post { staggerChildren(each = 65, y = 26f) }
    }

    /** Centred big title and grey subtitle, like iOS set-up screens. */
    private fun title(col: LinearLayout, t: String, sub: CharSequence) {
        col.addView(bigTitle(t, 28f).apply { gravity = Gravity.CENTER }, lp(MATCH, WRAP).apply { topMargin = dp(44) })
        col.addView(label(sub, 17f, C.sub).apply { gravity = Gravity.CENTER; setPadding(dp(8), dp(14), dp(8), dp(36)); setLineSpacing(0f, 1.15f) }, lp(MATCH, WRAP))
    }

    private fun status(col: LinearLayout) = label("", 14.5f, C.danger).also {
        it.gravity = Gravity.CENTER
        col.addView(it, lp(MATCH, WRAP).apply { topMargin = dp(14) })
    }

    /** Plain, borderless input that sits inside a glass card. */
    private fun bare(hint: String, value: String, type: Int) = field(hint, value, type).apply {
        background = null; setPadding(0, dp(18), 0, dp(18)); textSize = 20f
    }

    private fun showPhone() {
        val col = page()
        title(col, "Enter your phone number", "Enter your phone number to log in")

        // one frosted card: country row (tap to pick), hairline, "+91  Phone number"
        val card = vbox().apply { background = glass(dp(20).toFloat()); setPadding(dp(22), 0, 0, 0) }
        val country = label(countryFor("+91"), 20f, C.text)
        val countryRow = hbox().apply {
            setPadding(0, dp(18), dp(18), dp(18))
            background = ripple(null)
            addView(country, lp(0, WRAP, 1f))
            addView(icon(R.drawable.ic_chevron_right, C.iconOff, 20))
        }
        card.addView(countryRow, lp(MATCH, WRAP))
        card.addView(View(this).apply { setBackgroundColor(C.divider) }, lp(MATCH, 1))
        val cc = bare("+", "+91", InputType.TYPE_CLASS_PHONE).apply { filters = arrayOf(InputFilter.LengthFilter(5)) }
        val num = bare("Phone number", "", InputType.TYPE_CLASS_PHONE).apply { filters = arrayOf(InputFilter.LengthFilter(15)) }
        card.addView(hbox().apply {
            addView(cc, lp(WRAP, WRAP).apply { rightMargin = dp(14) })
            addView(num, lp(0, WRAP, 1f))
        }, lp(MATCH, WRAP))
        col.addView(card, lp(MATCH, WRAP))
        cc.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) { country.text = countryFor(s.toString()) }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        countryRow.setOnClickListener {
            android.app.AlertDialog.Builder(this).setTitle("Choose a country")
                .setItems(COUNTRIES.map { "${it.first}  (${it.second})" }.toTypedArray()) { _, i ->
                    cc.setText(COUNTRIES[i].second); num.requestFocus()
                }.show()
        }
        val st = status(col)

        val server = field("Server (https://… or host:port)", app.prefs.server).apply { visibility = View.GONE }
        val serverLink = label("Server: ${app.prefs.server}", 13f, C.sub).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(10), 0, dp(6))
            setOnClickListener { visibility = View.GONE; server.visibility = View.VISIBLE }
        }

        col.addView(View(this), lp(1, 0, 1f))
        val go = pillButton("Next") {}
        col.addView(go, lp(MATCH, WRAP).apply { topMargin = dp(24) })
        col.addView(label("Use email instead", 16f, C.accentHi, weight = 500).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(16), 0, dp(4))
            setOnClickListener {
                if (server.visibility == View.VISIBLE) app.prefs.server = server.text.toString().trim()
                showEmail(signUp = false)
            }
        }, lp(MATCH, WRAP))
        col.addView(serverLink, lp(MATCH, WRAP)); col.addView(server, lp(MATCH, WRAP))

        fun submit() {
            if (busy) return
            val digits = (cc.text.toString() + num.text.toString()).filter { it.isDigit() }
            val ccDigits = cc.text.toString().filter { it.isDigit() }
            val local = num.text.toString().filter { it.isDigit() }.trimStart('0')
            if (ccDigits.isEmpty() || local.length < 6 || digits.length > 15) {
                st.text = "Enter a valid phone number"; return
            }
            phone = "+$ccDigits$local"
            if (server.visibility == View.VISIBLE) app.prefs.server = server.text.toString().trim()
            busy = true; st.setTextColor(C.sub); st.text = "Checking…"
            thread {
                try {
                    val cfg = app.repo.api.authConfig()
                    useFirebase = cfg.firebase && firebaseReady
                    when {
                        useFirebase -> ui.post { sendFirebaseCode(st) }
                        cfg.devOtp -> { useFirebase = false; app.repo.api.otpStart(phone); ui.post { busy = false; showCode() } }
                        else -> fail(st, if (cfg.firebase) "This app build has no Firebase config yet" else "Phone sign-in isn't set up on the server")
                    }
                } catch (e: Api.ApiError) { fail(st, e.message) }
            }
        }
        go.setOnClickListener { submit() }
        num.setOnEditorActionListener { _, _, _ -> submit(); true }
        num.requestFocus()
    }

    /** Country name for a calling code ("+91" -> "India"). */
    private fun countryFor(cc: String) = COUNTRIES.firstOrNull { it.second == cc.trim() }?.first ?: "Country code"

    /** Second option: email + password. signUp switches between "Sign in" and "Create account". */
    private fun showEmail(signUp: Boolean) {
        val col = page { showPhone() }
        title(col, if (signUp) "Create an account" else "Sign in with email",
            if (signUp) "Use your email and a password of at least 8 characters." else "Enter the email and password you signed up with.")

        val email = field("Email", "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
        val pwType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        fun hidden(f: EditText) = f.apply { transformationMethod = android.text.method.PasswordTransformationMethod.getInstance(); typeface = sf(400) }
        val pw = hidden(field("Password", "", pwType))
        val pw2 = hidden(field("Confirm password", "", pwType))
        col.addView(email)
        col.addView(pw, lp(MATCH, WRAP).apply { topMargin = dp(12) })
        if (signUp) col.addView(pw2, lp(MATCH, WRAP).apply { topMargin = dp(12) })
        val show = label("Show password", 15f, C.accentHi, weight = 500).apply {
            setPadding(dp(6), dp(14), dp(12), dp(4))
            setOnClickListener {
                val isHidden = pw.transformationMethod is android.text.method.PasswordTransformationMethod
                for (f in listOf(pw, pw2)) {
                    f.transformationMethod = if (isHidden) null else android.text.method.PasswordTransformationMethod.getInstance()
                    f.setSelection(f.text.length)
                }
                text = if (isHidden) "Hide password" else "Show password"
            }
        }
        col.addView(show, lp(WRAP, WRAP))
        val st = status(col)
        col.addView(View(this), lp(1, 0, 1f))

        val go = pillButton(if (signUp) "Create account" else "Sign in") {}
        col.addView(go, lp(MATCH, WRAP).apply { topMargin = dp(12) })
        col.addView(label(if (signUp) "Already have an account? Sign in" else "New here? Create an account", 16f, C.accentHi, weight = 500).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(18), 0, dp(8))
            setOnClickListener { showEmail(!signUp) }
        }, lp(MATCH, WRAP))

        fun submit() {
            if (busy) return
            val e = email.text.toString().trim()
            val p = pw.text.toString()
            when {
                !android.util.Patterns.EMAIL_ADDRESS.matcher(e).matches() -> { st.setTextColor(C.danger); st.text = "Enter a valid email address"; return }
                signUp && p.length < 8 -> { st.setTextColor(C.danger); st.text = "Password must be at least 8 characters"; return }
                signUp && p != pw2.text.toString() -> { st.setTextColor(C.danger); st.text = "Passwords don't match"; return }
                p.isEmpty() -> { st.setTextColor(C.danger); st.text = "Enter your password"; return }
            }
            busy = true; st.setTextColor(C.sub); st.text = if (signUp) "Creating account…" else "Signing in…"
            thread {
                try {
                    val s = if (signUp) app.repo.api.emailRegister(e, p) else app.repo.api.emailLogin(e, p)
                    ui.post { onSession(s) }
                } catch (x: Api.ApiError) { fail(st, x.message) }
            }
        }
        go.setOnClickListener { submit() }
        (if (signUp) pw2 else pw).setOnEditorActionListener { _, _, _ -> submit(); true }
        email.requestFocus()
    }

    private fun showCode() {
        val col = page { showPhone() }
        title(col, "Verify your number",
            if (useFirebase) "Enter the code we sent by SMS to $phone"
            else "Dev mode: the 6-digit code for $phone is printed in the server log.")

        val code = field("", "", InputType.TYPE_CLASS_NUMBER).apply {
            gravity = Gravity.CENTER; textSize = 30f; letterSpacing = 0.5f; typeface = sf(600); setTextColor(C.navy)
            filters = arrayOf(InputFilter.LengthFilter(6)); hint = "––––––"
        }
        col.addView(code, lp(MATCH, WRAP))
        val st = status(col)

        val resend = label("", 14f, C.sub).apply { gravity = Gravity.CENTER; setPadding(0, dp(24), 0, 0) }
        col.addView(resend, lp(MATCH, WRAP))
        var left = 30
        val tick = object : Runnable {
            override fun run() {
                if (left > 0) { resend.setTextColor(C.sub); resend.text = "Resend code in 0:%02d".format(left); left--; ui.postDelayed(this, 1000) }
                else { resend.setTextColor(C.accentHi); resend.text = "Resend code" }
            }
        }
        ui.post(tick)
        resend.setOnClickListener {
            if (left > 0 || busy) return@setOnClickListener
            left = 30; ui.post(tick)
            if (useFirebase) sendFirebaseCode(st)
            else thread { try { app.repo.api.otpStart(phone) } catch (e: Api.ApiError) { fail(st, e.message) } }
        }

        col.addView(View(this), lp(1, 0, 1f))
        fun submit() {
            val c = code.text.toString()
            if (c.length != 6 || busy) return
            busy = true; st.setTextColor(C.sub); st.text = "Verifying…"
            if (useFirebase) {
                val id = verificationId ?: return fail(st, "Ask for a new code")
                signInFirebase(PhoneAuthProvider.getCredential(id, c), st)
            } else thread {
                try { val s = app.repo.api.otpVerify(phone, c); ui.post { onSession(s) } }
                catch (e: Api.ApiError) { fail(st, e.message) }
            }
        }
        col.addView(pillButton("Verify") { submit() }, lp(MATCH, WRAP).apply { topMargin = dp(24) })
        code.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) { if (s?.length == 6) submit() }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        code.requestFocus()
        showKeyboard(code)
    }

    private fun showName() {
        val col = page()
        title(col, "Your profile", "Add your name so friends know it's you.")
        val nameAv = avatar(app.prefs.displayName.takeIf { !it.startsWith("+") && '@' !in it } ?: "?", app.prefs.userId, 96)
        col.addView(nameAv, LinearLayout.LayoutParams(dp(96), dp(96)).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(28) })
        val name = field("Your name", app.prefs.displayName.takeIf { !it.startsWith("+") && '@' !in it } ?: "",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS).apply { filters = arrayOf(InputFilter.LengthFilter(40)) }
        col.addView(name)
        val st = status(col)
        col.addView(View(this), lp(1, 0, 1f))
        fun submit() {
            val n = name.text.toString().trim()
            if (n.isEmpty() || busy) { if (n.isEmpty()) st.text = "Enter your name"; return }
            busy = true; st.setTextColor(C.sub); st.text = "Saving…"
            thread {
                try { val u = app.repo.api.setName(n); ui.post { app.repo.onProfile(u); goHome() } }
                catch (e: Api.ApiError) { fail(st, e.message) }
            }
        }
        col.addView(pillButton("Done") { submit() }, lp(MATCH, WRAP).apply { topMargin = dp(24) })
        name.setOnEditorActionListener { _, _, _ -> submit(); true }
        name.requestFocus()
    }

    // ---------------------------------------------------------------- Firebase

    private fun sendFirebaseCode(st: TextView) {
        val cb = object : PhoneAuthProvider.OnVerificationStateChangedCallbacks() {
            // Android read the SMS itself (or instant verification): no typing needed.
            override fun onVerificationCompleted(cred: PhoneAuthCredential) { busy = true; signInFirebase(cred, st) }
            override fun onVerificationFailed(e: FirebaseException) { fail(st, e.message ?: "Couldn't send the code") }
            override fun onCodeSent(id: String, token: PhoneAuthProvider.ForceResendingToken) {
                val first = verificationId == null
                verificationId = id; resendToken = token; busy = false
                if (first) showCode()
            }
        }
        val opts = PhoneAuthOptions.newBuilder(FirebaseAuth.getInstance())
            .setPhoneNumber(phone).setTimeout(60L, TimeUnit.SECONDS).setActivity(this).setCallbacks(cb)
        resendToken?.let { opts.setForceResendingToken(it) }
        PhoneAuthProvider.verifyPhoneNumber(opts.build())
    }

    private fun signInFirebase(cred: PhoneAuthCredential, st: TextView) {
        val auth = FirebaseAuth.getInstance()
        auth.signInWithCredential(cred).addOnCompleteListener(this) { t ->
            val user = t.result?.user
            if (!t.isSuccessful || user == null) return@addOnCompleteListener fail(st, "Wrong or expired code")
            user.getIdToken(true).addOnCompleteListener(this) { tt ->
                val idToken = tt.result?.token
                if (!tt.isSuccessful || idToken == null) return@addOnCompleteListener fail(st, "Verification failed, try again")
                thread {
                    try {
                        val s = app.repo.api.firebaseLogin(idToken)
                        auth.signOut() // our own server session takes over from here
                        ui.post { onSession(s) }
                    } catch (e: Api.ApiError) { fail(st, e.message) }
                }
            }
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun onSession(s: Api.Session) {
        busy = false
        app.repo.onLoggedIn(s)
        if (s.isNew || app.repo.needsProfile) showName() else goHome()
    }

    private fun fail(st: TextView, msg: String?) {
        ui.post { busy = false; st.setTextColor(C.danger); st.text = msg ?: "Something went wrong" }
        Unit
    }

    private fun showKeyboard(v: EditText) = v.post {
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(v, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun goHome() {
        startActivity(Intent(this, HomeActivity::class.java))
        finish()
    }

    companion object {
        private val COUNTRIES = listOf(
            "India" to "+91", "United States" to "+1", "United Kingdom" to "+44", "Bangladesh" to "+880",
            "Nepal" to "+977", "Sri Lanka" to "+94", "Pakistan" to "+92", "United Arab Emirates" to "+971",
            "Saudi Arabia" to "+966", "Qatar" to "+974", "Singapore" to "+65", "Malaysia" to "+60",
            "Australia" to "+61", "Germany" to "+49", "France" to "+33", "Japan" to "+81",
        )
    }
}
