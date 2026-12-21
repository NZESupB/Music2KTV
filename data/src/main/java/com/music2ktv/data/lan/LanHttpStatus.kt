package com.music2ktv.data.lan

enum class LanHttpStatus(
    val code: Int,
) {
    BAD_REQUEST(400),
    NOT_FOUND(404),
    CONFLICT(409),
}

class LanApiException(
    val status: LanHttpStatus,
    message: String,
    val code: String =
        when (status) {
            LanHttpStatus.NOT_FOUND -> "not_found"
            LanHttpStatus.CONFLICT -> "conflict"
            LanHttpStatus.BAD_REQUEST -> "invalid_request"
        },
) : IllegalArgumentException(message)
