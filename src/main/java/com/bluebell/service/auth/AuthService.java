package com.bluebell.service.auth;

import com.bluebell.dto.response.AuthResponse;
import com.bluebell.dto.response.UserResponse;

import java.util.UUID;

public interface AuthService {
    AuthResponse refresh(String refreshToken);
    void logout(String token);
    void deleteUser(UUID id);
    UserResponse getMe();
}
