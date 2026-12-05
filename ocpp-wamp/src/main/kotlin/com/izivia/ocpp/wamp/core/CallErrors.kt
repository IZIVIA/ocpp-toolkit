package com.izivia.ocpp.wamp.core

import com.izivia.ocpp.utils.MessageErrorCode
import com.izivia.ocpp.wamp.messages.WampMessage

/**
 * The CALLERROR answering the call [msgId] whose handling failed, on the server as on the client. OCPP-J 1.6 §4.2.3:
 * "If there are no error details you MUST fill in an empty object {}". The failure itself is never sent to the peer.
 */
internal fun internalErrorFor(msgId: String) =
    WampMessage.CallError(msgId, MessageErrorCode.INTERNAL_ERROR, "Internal error", "{}")
