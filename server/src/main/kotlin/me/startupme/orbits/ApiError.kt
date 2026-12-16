package me.startupme.orbits

import me.startupme.orbits.proto.v1.Error

class ApiError(val code: Error.Code, override val message: String) : RuntimeException(message) {
    fun toProto(): Error = Error.newBuilder().setCode(code).setMessage(message).build()
}

fun invalid(message: String) = ApiError(Error.Code.INVALID, message)
fun notFound(message: String) = ApiError(Error.Code.NOT_FOUND, message)
fun forbidden(message: String) = ApiError(Error.Code.FORBIDDEN, message)
fun unauthenticated(message: String) = ApiError(Error.Code.UNAUTHENTICATED, message)
fun rateLimited() = ApiError(Error.Code.RATE_LIMITED, "too many attempts, try again later")
