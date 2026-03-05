package com.hochbichler.api;

import java.util.Map;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ResourceController {

    @GetMapping("/api/resource")
    public Map<String, String> getResource(@AuthenticationPrincipal Jwt jwt) {
        return Map.of("message",
            "Hello " + jwt.getClaimAsString("preferred_username") + ", you have channel access");
    }
}
