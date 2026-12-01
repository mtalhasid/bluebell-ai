package com.bluebell.service.auth;

import com.bluebell.dto.response.AuthResponse;
import com.bluebell.dto.response.UserResponse;
import com.bluebell.entity.User;
import com.bluebell.exception.AppException;
import com.bluebell.repository.UserRepository;
import com.bluebell.security.JwtService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
@RequiredArgsConstructor
public class AuthServiceImpl implements AuthService {

    private final JwtService jwtService;
    private final UserRepository userRepository;

    private UserResponse mapToResponse(User user) {
        return new UserResponse(
                user.getId(),
                user.getUsername(),
                user.getEmail(),
                user.getCreatedAt(),
                user.getUpdatedAt());
    }

    private User getUserByRefreshToken(String rawToken) {
        return userRepository.findByRefreshToken(jwtService.hashToken(rawToken))
                .orElseThrow(() -> new AppException("Invalid token", HttpStatus.NOT_FOUND));
    }

    private void saveRefreshToken(User user, String rawToken) {
        user.setRefreshToken(jwtService.hashToken(rawToken));
        userRepository.save(user);
    }

    @Override
    @Transactional
    public AuthResponse refresh(String refreshToken) {
        if (!jwtService.isTokenValid(refreshToken)) {
            throw new AppException("Token not found", HttpStatus.UNPROCESSABLE_ENTITY);
        }
        User user = getUserByRefreshToken(refreshToken);
        String accessToken = jwtService.generateAccessToken(user.getId());
        String newRefreshToken = jwtService.generateRefreshToken(user.getId());
        saveRefreshToken(user, newRefreshToken);
        return new AuthResponse(accessToken, newRefreshToken);
    }

    @Override
    public void logout(String token) {
        User user = getUserByRefreshToken(token);
        user.setRefreshToken(null);
        userRepository.save(user);
    }

    @Override
    @Transactional
    public void deleteUser(UUID id) {
        User user = userRepository.findById(id)
                .orElseThrow(() -> new AppException("User not found", HttpStatus.NOT_FOUND));
        userRepository.delete(user);
    }

    @Override
    public UserResponse getMe() {
        UUID userId = getAuthenticatedUserId();
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new AppException("User not found", HttpStatus.NOT_FOUND));
        return mapToResponse(user);
    }

    private UUID getAuthenticatedUserId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof UUID userId)) {
            throw new AppException("Unauthorized", HttpStatus.UNAUTHORIZED);
        }
        return userId;
    }
}
