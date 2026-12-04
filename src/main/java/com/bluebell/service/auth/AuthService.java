package com.bluebell.service.auth;

import com.bluebell.dto.response.AuthResponse;
import com.bluebell.dto.response.UserResponse;

public interface AuthService {
    AuthResponse refresh(String refreshToken);
    void logout(String token);
    UserResponse getMe();
}
