package dev.phonerelay

import android.content.Context

internal class RegistrationStateStore(context: Context) : RegistrationCheckStore {
    private val preferences = context.getSharedPreferences("connection-check", Context.MODE_PRIVATE)

    @Synchronized
    override fun read(): RegistrationCheckState {
        val receiptOwner = preferences.getString("receiverReceiptOwner", null)
        val problem = preferences.getString("problem", null)
        return RegistrationCheckState(
            expectedOwner = preferences.getString("expectedUser", null),
            generation = preferences.getLong("generation", 0),
            receipt = receiptOwner?.let(::RegistrationReceipt),
            problem =
                problem?.let {
                    ConnectionProblem(it, preferences.getBoolean("requiresSetup", false), preferences.getBoolean("retryable", false))
                },
            notified = preferences.getBoolean("notified", false),
        )
    }

    @Synchronized
    override fun update(change: (RegistrationCheckState) -> RegistrationCheckState): RegistrationCheckState {
        val state = change(read())
        val editor =
            preferences.edit()
                .putString("expectedUser", state.expectedOwner)
                .putLong("generation", state.generation)
                .putString("receiverReceiptOwner", state.receipt?.owner)
                .putString("problem", state.problem?.reason)
                .putBoolean("requiresSetup", state.problem?.requiresSetup == true)
                .putBoolean("retryable", state.problem?.retryable == true)
                .putBoolean("notified", state.notified)
        // Sign-in and push era fields. The owner ID kept its value, so the expected owner carries over, but
        // "receiptUser" acknowledged the Firebase backend: the receiver starts empty and needs a check.
        editor.remove("validatedAt").remove("requiresSignIn").remove("receiptUser").remove("receiptRevision")
            .remove("receiverReceiptRevision")
        check(editor.commit()) { "Could not save connection check state" }
        return state
    }
}
