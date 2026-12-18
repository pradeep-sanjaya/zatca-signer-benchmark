package com.rnd.zatca.invoice;

import java.util.List;

/** Maps 1:1 to an RFC 9457 problem response. */
public class ApiException extends RuntimeException {
    public final int status;
    public final String title;
    public final List<FieldError> errors;

    public ApiException(int status, String title, String detail, List<FieldError> errors) {
        super(detail);
        this.status = status;
        this.title = title;
        this.errors = errors;
    }

    public static ApiException validation(List<FieldError> errors) {
        return new ApiException(400, "Validation failed", errors.size() + " field(s) invalid", errors);
    }

    public static ApiException badRequest(String detail) {
        return new ApiException(400, "Malformed request", detail, List.of());
    }

    public static ApiException notFound(String detail) {
        return new ApiException(404, "Not found", detail, List.of());
    }

    public static ApiException conflict(String detail) {
        return new ApiException(409, "Conflict", detail, List.of());
    }

    public static ApiException unprocessable(String detail, List<FieldError> errors) {
        return new ApiException(422, "Business rule violated", detail, errors);
    }
}
