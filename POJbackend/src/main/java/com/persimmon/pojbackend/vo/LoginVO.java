package com.persimmon.pojbackend.vo;

import lombok.*;

@Data
@AllArgsConstructor
@NoArgsConstructor
public class LoginVO {
    String accessToken;
    long expiresIn;

}