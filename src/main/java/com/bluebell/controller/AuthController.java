package com.bluebell.controller;

import com.bluebell.dto.request.RefreshTokenRequest;
import com.bluebell.dto.response.ApiResponse;
import com.bluebell.dto.response.AuthResponse;
import com.bluebell.dto.response.UserResponse;
import com.bluebell.service.auth.AuthService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/auth")
@RequiredArgsConstructor
public class AuthController {

    private final AuthService authService;

    @PostMapping("/refresh")
    public ResponseEntity<ApiResponse<AuthResponse>> refresh(@Valid @RequestBody RefreshTokenRequest request) {
        AuthResponse data = authService.refresh(request.refreshToken());
        return ResponseEntity.ok(success(HttpStatus.OK, data));
    }

    @PostMapping("/logout")
    public ResponseEntity<ApiResponse<Void>> logout(@Valid @RequestBody RefreshTokenRequest request) {
        authService.logout(request.refreshToken());
        return ResponseEntity.ok(success(HttpStatus.OK, null));
    }

    @GetMapping("/me")
    public ResponseEntity<ApiResponse<UserResponse>> getMe() {
        UserResponse data = authService.getMe();
        return ResponseEntity.ok(success(HttpStatus.OK, data));
    }

    @DeleteMapping("/me")
    public ResponseEntity<ApiResponse<Void>> deleteUser() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        UUID id = (UUID) authentication.getPrincipal();
        authService.deleteUser(id);
        return ResponseEntity.ok(success(HttpStatus.OK, null));
    }

    private static <T> ApiResponse<T> success(HttpStatus status, T data) {
        return ApiResponse.<T>builder()
                .success(true)
                .statusCode(status.value())
                .message("Success")
                .data(data)
                .build();
    }
}
