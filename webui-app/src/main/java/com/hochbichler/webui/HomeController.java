package com.hochbichler.webui;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientService;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

@Controller
public class HomeController {

    private final OAuth2AuthorizedClientService authorizedClientService;
    private final ObjectMapper objectMapper;

    public HomeController(OAuth2AuthorizedClientService authorizedClientService) {
        this.authorizedClientService = authorizedClientService;
        this.objectMapper = new ObjectMapper();
    }

    @GetMapping("/")
    public String home(@AuthenticationPrincipal OidcUser principal,
                       OAuth2AuthenticationToken authToken,
                       Model model) {

        model.addAttribute("username", principal.getPreferredUsername());
        model.addAttribute("email", principal.getEmail());

        String resourceAccessJson = extractResourceAccess(principal, authToken);
        model.addAttribute("resourceAccess", resourceAccessJson);

        String roles = principal.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .collect(Collectors.joining(", "));
        model.addAttribute("roles", roles);

        return "home";
    }

    private String extractResourceAccess(OidcUser principal, OAuth2AuthenticationToken authToken) {
        // First try: resource_access from ID token
        Object resourceAccess = principal.getIdToken().getClaim("resource_access");

        if (resourceAccess == null) {
            // Fallback: decode access token and extract resource_access
            resourceAccess = extractFromAccessToken(authToken);
        }

        if (resourceAccess != null) {
            try {
                return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(resourceAccess);
            } catch (JsonProcessingException e) {
                return "Error formatting resource_access: " + e.getMessage();
            }
        }

        return "No resource_access claim found";
    }

    @SuppressWarnings("unchecked")
    private Object extractFromAccessToken(OAuth2AuthenticationToken authToken) {
        try {
            OAuth2AuthorizedClient client = authorizedClientService.loadAuthorizedClient(
                    authToken.getAuthorizedClientRegistrationId(),
                    authToken.getName());

            if (client == null || client.getAccessToken() == null) {
                return null;
            }

            String tokenValue = client.getAccessToken().getTokenValue();
            String[] parts = tokenValue.split("\\.");
            if (parts.length < 2) {
                return null;
            }

            byte[] decodedBytes = Base64.getUrlDecoder().decode(parts[1]);
            String payload = new String(decodedBytes, StandardCharsets.UTF_8);
            Map<String, Object> claims = objectMapper.readValue(payload, Map.class);

            return claims.get("resource_access");
        } catch (Exception e) {
            return null;
        }
    }
}
