package app.guardianmode.ui.onboarding

import com.google.firebase.FirebaseNetworkException
import com.google.firebase.functions.FirebaseFunctionsException
import java.io.IOException

/** What the setup-code screen says when a code can't be checked or claimed (GM-FAM-004, GM-FAM-006). */
object PairingErrors {
    const val NOT_FOUND = "That code didn't work. Double check it with your family member."
    const val EXPIRED = "That code has expired. Ask your family member for a new one."
    const val OFFLINE = "The phone isn't connected to the internet. Connect to Wi-Fi and try again."
    const val OTHER = "That didn't work. Try again in a minute."

    /**
     * [online] is whether Android has a network right now. Offline, Firebase Auth fails before
     * any callable runs, with a FirebaseNetworkException, and a callable that can't connect
     * fails as INTERNAL with the IOException as its cause; neither carries UNAVAILABLE, so a
     * parent in airplane mode used to read "Try again in a minute" (GM-FAM-006).
     */
    fun text(error: Throwable, online: Boolean): String {
        val code = (error as? FirebaseFunctionsException)?.code
        return when {
            code == FirebaseFunctionsException.Code.NOT_FOUND -> NOT_FOUND
            code == FirebaseFunctionsException.Code.FAILED_PRECONDITION -> EXPIRED
            !online -> OFFLINE
            code == FirebaseFunctionsException.Code.UNAVAILABLE || code == FirebaseFunctionsException.Code.DEADLINE_EXCEEDED -> OFFLINE
            generateSequence(error) { it.cause }.take(8).any { it is FirebaseNetworkException || it is IOException } -> OFFLINE
            else -> OTHER
        }
    }
}
