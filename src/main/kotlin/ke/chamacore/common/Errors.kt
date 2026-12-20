package ke.chamacore.common

import org.slf4j.LoggerFactory
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler

/** A business rule was broken; the message is safe to show to the caller. */
open class DomainException(val status: HttpStatus, val code: String, message: String) : RuntimeException(message)

class NotFound(what: String) : DomainException(HttpStatus.NOT_FOUND, "not_found", "$what not found")

class Forbidden(message: String) : DomainException(HttpStatus.FORBIDDEN, "forbidden", message)

class Conflict(code: String, message: String) : DomainException(HttpStatus.CONFLICT, code, message)

class Unprocessable(code: String, message: String) : DomainException(HttpStatus.UNPROCESSABLE_CONTENT, code, message)

@RestControllerAdvice
class ErrorHandler : ResponseEntityExceptionHandler() {
    private val log = LoggerFactory.getLogger(javaClass)

    @ExceptionHandler(DomainException::class)
    fun domain(e: DomainException): ResponseEntity<ProblemDetail> =
        problem(e.status, e.code, e.message ?: e.code)

    @ExceptionHandler(IllegalArgumentException::class)
    fun badInput(e: IllegalArgumentException): ResponseEntity<ProblemDetail> =
        problem(HttpStatus.BAD_REQUEST, "invalid", e.message ?: "invalid request")

    @ExceptionHandler(DataIntegrityViolationException::class)
    fun integrity(e: DataIntegrityViolationException): ResponseEntity<ProblemDetail> {
        log.warn("integrity violation: {}", e.mostSpecificCause.message)
        return problem(HttpStatus.CONFLICT, "conflict", "the request conflicts with existing data")
    }

    /** Anything unexpected: log it, never leak SQL or stack traces to the caller. */
    @ExceptionHandler(Exception::class)
    fun unexpected(e: Exception): ResponseEntity<ProblemDetail> {
        log.error("unhandled error", e)
        return problem(HttpStatus.INTERNAL_SERVER_ERROR, "internal", "something went wrong")
    }

    private fun problem(status: HttpStatus, code: String, detail: String): ResponseEntity<ProblemDetail> {
        val body = ProblemDetail.forStatusAndDetail(status, detail)
        body.setProperty("code", code)
        return ResponseEntity.status(status).body(body)
    }
}
