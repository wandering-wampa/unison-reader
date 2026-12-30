package dev.homescreenreader

import android.text.InputType
import android.widget.EditText
import kotlin.concurrent.thread

internal const val TV_GATEWAY = BuildConfig.TV_GATEWAY

/** Clears and revokes any paired `household-link` session on both Phone and Fire TV. */
internal fun MainActivity.unlinkHouseholdLink(): Boolean = videoScreens.store.unlinkHousehold(state.deviceId)

internal fun MainActivity.unlinkTv() {
    unlinkHouseholdLink()
}

/** Only the existing account may link a scoped session. */
internal fun MainActivity.connectTv() {
    if (!BuildConfig.TV_BUILD || state.serverToken.isBlank()) return
    val origin=state.serverUrl
    val user=state.serverUser
    if (ServerClient.normalize(origin).trimEnd('/')!=BuildConfig.DEFAULT_SERVER || user.isBlank()) {
        note("Sign in to your home Reader account first.")
        return
    }
    val input=PlainEditText(this).apply {
        inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        hint="Household password"
        setTextColor(ui.ink)
        setHintTextColor(ui.muted)
        minimumHeight=ui.dp(48)
        ui.remoteFocus(this)
        isSaveEnabled=false
        isSingleLine=true
    }
    val dialog=UnisonDialogBuilder(this).setTitle("Watch as $user")
        .setMessage("Sign in to the household video library.")
        .setView(input).setNegativeButton("Cancel",null).setPositiveButton("Sign in",null).show()
    val button=dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE)
    button.setOnClickListener {
        val password=input.text.toString()
        if(password.isBlank()) return@setOnClickListener
        input.text.clear()
        button.isEnabled=false
        val device=state.deviceId
        thread {
            val result=runCatching { ServerClient(TV_GATEWAY,"",device).login(user,password,"TV · "+android.os.Build.MODEL) }
            runOnUiThread {
                val session=result.getOrNull()
                if(gone() || !dialog.isShowing || origin!=state.serverUrl || state.serverUser!=user || state.serverToken.isBlank()) {
                    if(session!=null) thread { runCatching { ServerClient(TV_GATEWAY,session.first,device).signOutDevice(session.first.take(8)) } }
                    return@runOnUiThread
                }
                button.isEnabled=true
                if(session==null || !session.second.name.equals(user,true)) {
                    input.error="Check your Household password and TV connection."
                    return@runOnUiThread
                }
                unlinkTv()
                videoScreens.store.forget()
                getSharedPreferences("household-link",0).edit().putString("origin",origin)
                    .putString("username",user).putString("endpoint",TV_GATEWAY).putString("session",session.first).commit()
                dialog.dismiss()
                thread {
                    runCatching { videoScreens.store.refresh(state) }
                    runOnUiThread { if(!gone() && state.serverUser==user && state.serverToken.isNotBlank()) open("watchHome") }
                }
            }
        }
    }
}
