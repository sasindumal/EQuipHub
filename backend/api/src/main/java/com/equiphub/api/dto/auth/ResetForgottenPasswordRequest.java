package com.equiphub.api.dto.auth;

import com.equiphub.api.dto.user.ResetPasswordRequest;
import jakarta.validation.constraints.NotBlank;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;

/** The new password, under the same rules as an admin reset, plus the token from the emailed link. */
@Data
@EqualsAndHashCode(callSuper = true)
public class ResetForgottenPasswordRequest extends ResetPasswordRequest {

    @ToString.Exclude
    @NotBlank(message = "Token is required")
    private String token;
}
