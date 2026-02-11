package com.library.polargx.data.push.remote.track

import com.library.polargx.data.push.model.PushEventModel
import kotlinx.serialization.InternalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@OptIn(InternalSerializationApi::class)
@Serializable
data class PushTrackRequest(
    @SerialName("organizationUnid")
    val organizationUnid: String?,
    @SerialName("pushUnid")
    val pushUnid: String?,
    @SerialName("action")
    val action: String?,
) {
    companion object {
        fun from(event: PushEventModel?): PushTrackRequest? {
            if (event == null) return null
            return PushTrackRequest(
                organizationUnid = event.organizationUnid,
                pushUnid = event.pushUnid,
                action = event.action
            )
        }
    }
}