package local.agent.platform.controller;

import local.agent.platform.api.Result;
import local.agent.platform.service.AccountException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

@RestControllerAdvice
class AccountErrors {
    private static final Logger log = LoggerFactory.getLogger(AccountErrors.class);

    @ExceptionHandler(AccountException.class)
    ResponseEntity<Result<Void>> accountError(AccountException error) {
        return ResponseEntity.status(error.status()).body(Result.error(error.code(), error.getMessage()));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, HttpMediaTypeNotSupportedException.class,
            MethodArgumentTypeMismatchException.class})
    ResponseEntity<Result<Void>> invalidInput() {
        return accountError(new AccountException(1000));
    }

    @ExceptionHandler(NoResourceFoundException.class)
    ResponseEntity<Void> missingResource() {
        return ResponseEntity.notFound().build();
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Result<Void>> unexpected(Exception error) {
        log.error("Request failed ({})", error.getClass().getSimpleName());
        return accountError(new AccountException(1099));
    }
}
