package io.github.kiravideo.infra.web;

import org.springframework.context.annotation.Profile;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionTimedOutException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

@RestControllerAdvice
@Profile("!worker")
class ApiProblemAdvice extends ResponseEntityExceptionHandler {

    @ExceptionHandler({
        CannotGetJdbcConnectionException.class,
        QueryTimeoutException.class,
        CannotAcquireLockException.class,
        TransactionTimedOutException.class,
        CannotCreateTransactionException.class
    })
    ResponseEntity<ProblemDetail> databaseBusy(Exception ignored) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(
                        ProblemDetail.forStatusAndDetail(
                                HttpStatus.SERVICE_UNAVAILABLE, "数据库繁忙或暂不可用，请稍后重试"));
    }
}
