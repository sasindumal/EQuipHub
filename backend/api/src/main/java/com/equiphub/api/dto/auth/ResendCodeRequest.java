package com.equiphub.api.dto.auth;

import lombok.Data;

@Data
public class ResendCodeRequest {
    private String email;
}
