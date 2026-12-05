package com.perbillion.orchestrator.dto;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Bean-validation rules on ForecastRequest, tested directly against the
 * Jakarta validator. These are the rules @Valid enforces in the controller.
 */
class ForecastRequestValidationTest {

    private final Validator validator =
            Validation.buildDefaultValidatorFactory().getValidator();

    private ForecastRequest validRequest() {
        ForecastRequest request = new ForecastRequest();
        request.setUserId("user-1");
        request.setTicker("AAPL");
        request.setForecastHorizon(12);
        request.setModelType("auto");
        return request;
    }

    @Test
    void validRequest_hasNoViolations() {
        assertTrue(validator.validate(validRequest()).isEmpty());
    }

    @Test
    void lowercaseTicker_isRejected() {
        ForecastRequest request = validRequest();
        request.setTicker("aapl");

        Set<ConstraintViolation<ForecastRequest>> violations = validator.validate(request);
        assertEquals(1, violations.size());
        assertTrue(violations.iterator().next().getMessage().contains("uppercase"));
    }

    @Test
    void sixCharacterTicker_isRejected() {
        ForecastRequest request = validRequest();
        request.setTicker("TOOLONG");

        assertFalse(validator.validate(request).isEmpty());
    }

    @Test
    void blankUserId_isRejected() {
        ForecastRequest request = validRequest();
        request.setUserId("");

        assertFalse(validator.validate(request).isEmpty());
    }

    @Test
    void horizonZero_isRejected() {
        ForecastRequest request = validRequest();
        request.setForecastHorizon(0);

        assertFalse(validator.validate(request).isEmpty());
    }

    @Test
    void horizon53_isRejected() {
        ForecastRequest request = validRequest();
        request.setForecastHorizon(53);

        assertFalse(validator.validate(request).isEmpty());
    }

    @Test
    void invalidModelType_isRejected() {
        ForecastRequest request = validRequest();
        request.setModelType("LSTM");

        assertFalse(validator.validate(request).isEmpty());
    }
}
