/**
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements. See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership. The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.fineract.infrastructure.security.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.apache.fineract.infrastructure.core.serialization.ToApiJsonSerializer;
import org.apache.fineract.infrastructure.security.config.MoltaJwtHelper;
import org.apache.fineract.infrastructure.security.data.AuthenticatedUserData;
import org.apache.fineract.infrastructure.security.data.CustomAuthenticatedUserData;
import org.apache.fineract.infrastructure.security.service.SpringSecurityPlatformSecurityContext;
import org.apache.fineract.infrastructure.security.service.TenantAwareJpaPlatformUserDetailsService;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.portfolio.client.service.ClientReadPlatformService;
import org.apache.fineract.useradministration.domain.AppUser;
import org.apache.fineract.useradministration.exception.UnAuthenticatedUserException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.test.util.ReflectionTestUtils;

@SuppressWarnings("unchecked")
class CustomOAuthenticationApiResourceTest {

    private static final String SECRET = "0123456789abcdef0123456789abcdef";
    private static final String PASSWORD_FINGERPRINT_CLAIM = "passwordFingerprint";
    private static final String USERNAME = "officer";
    private static final String PASSWORD_HASH = "{bcrypt}current";
    private static final String CREDENTIALS = "{\"username\":\"officer\",\"password\":\"secret\"}";

    private final DaoAuthenticationProvider authenticationProvider = mock(DaoAuthenticationProvider.class);
    private final ToApiJsonSerializer<AuthenticatedUserData> serializer = mock(ToApiJsonSerializer.class);
    private final SpringSecurityPlatformSecurityContext securityContext = mock(SpringSecurityPlatformSecurityContext.class);
    private final TenantAwareJpaPlatformUserDetailsService userDetailsService = mock(TenantAwareJpaPlatformUserDetailsService.class);
    private final AppUser user = mock(AppUser.class);

    private RSAPublicKey publicKey;
    private MoltaJwtHelper jwtHelper;
    private CustomOAuthenticationApiResource resource;

    @BeforeEach
    void setUp() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair keyPair = generator.generateKeyPair();
        publicKey = (RSAPublicKey) keyPair.getPublic();
        jwtHelper = new MoltaJwtHelper((RSAPrivateKey) keyPair.getPrivate(), publicKey, new JWT());
        ReflectionTestUtils.setField(jwtHelper, "jwtMinuteDuration", 10);
        ReflectionTestUtils.setField(jwtHelper, "refreshDayDuration", 7);
        ReflectionTestUtils.setField(jwtHelper, "refreshSecret", SECRET);
        ReflectionTestUtils.setField(jwtHelper, "passwordFingerprintClaim", PASSWORD_FINGERPRINT_CLAIM);

        when(user.getUsername()).thenReturn(USERNAME);
        when(user.getPassword()).thenReturn(PASSWORD_HASH);
        when(user.isEnabled()).thenReturn(true);
        when(user.isAccountNonLocked()).thenReturn(true);
        when(user.isAccountNonExpired()).thenReturn(true);
        when(user.isCredentialsNonExpired()).thenReturn(true);
        when(user.getRoles()).thenReturn(Set.of());
        when(user.getOffice()).thenReturn(mock(Office.class));
        grantPermission("LOAN_OFFICER");
        when(userDetailsService.loadUserByUsername(USERNAME)).thenReturn(user);
        when(authenticationProvider.authenticate(any()))
                .thenAnswer(invocation -> new UsernamePasswordAuthenticationToken(user, null, user.getAuthorities()));

        resource = new CustomOAuthenticationApiResource(authenticationProvider, serializer, securityContext,
                mock(ClientReadPlatformService.class), jwtHelper, userDetailsService);
    }

    @Test
    void loginIssuesRefreshTokenThatLastsSevenDays() {
        resource.authenticate(CREDENTIALS, false);

        CustomAuthenticatedUserData response = serializedResponse();
        assertNotNull(response.getBearerToken());
        Instant expiry = JWT.decode(response.getRefreshToken()).getExpiresAtAsInstant();
        assertEquals(7, Duration.between(Instant.now(), expiry.plusSeconds(60)).toDays());
    }

    @Test
    void loginIssuesAccessTokenThatLastsTenMinutes() {
        resource.authenticate(CREDENTIALS, false);

        CustomAuthenticatedUserData response = serializedResponse();
        Instant expiry = JWT.decode(response.getBearerToken()).getExpiresAtAsInstant();
        assertEquals(10, Duration.between(Instant.now(), expiry.plusSeconds(30)).toMinutes());
    }

    @Test
    void refreshReturnsAccessTokenWithCurrentPermissionsAndNoNewRefreshToken() {
        String refreshToken = jwtHelper.createRefreshToken(USERNAME, PASSWORD_HASH);
        grantPermission("TEAM_LEAD");

        resource.refresh(refreshBody(refreshToken));

        CustomAuthenticatedUserData response = serializedResponse();
        assertEquals(List.of("TEAM_LEAD"), JWT.decode(response.getBearerToken()).getClaim("permissions").asList(String.class));
        assertNull(response.getRefreshToken());
    }

    @Test
    void refreshTokenCannotBeUsedAsAccessToken() {
        String refreshToken = jwtHelper.createRefreshToken(USERNAME, PASSWORD_HASH);
        NimbusJwtDecoder accessTokenDecoder = NimbusJwtDecoder.withPublicKey(publicKey).build();

        assertThrows(JwtException.class, () -> accessTokenDecoder.decode(refreshToken));
    }

    @Test
    void accessTokenCannotBeUsedAsRefreshToken() {
        resource.authenticate(CREDENTIALS, false);

        assertRejected(serializedResponse().getBearerToken());
    }

    @Test
    void passwordChangeInvalidatesRefreshToken() {
        String refreshToken = jwtHelper.createRefreshToken(USERNAME, PASSWORD_HASH);
        when(user.getPassword()).thenReturn("{bcrypt}changed");

        assertRejected(refreshToken);
    }

    @Test
    void disabledOrDeletedUserCannotRefresh() {
        String refreshToken = jwtHelper.createRefreshToken(USERNAME, PASSWORD_HASH);
        when(userDetailsService.loadUserByUsername(USERNAME)).thenThrow(new UsernameNotFoundException(USERNAME));

        assertRejected(refreshToken);
    }

    @Test
    void lockedUserCannotRefresh() {
        String refreshToken = jwtHelper.createRefreshToken(USERNAME, PASSWORD_HASH);
        when(user.isAccountNonLocked()).thenReturn(false);

        assertRejected(refreshToken);
    }

    @Test
    void userWhoMustRenewPasswordCannotRefresh() {
        String refreshToken = jwtHelper.createRefreshToken(USERNAME, PASSWORD_HASH);
        when(securityContext.doesPasswordHasToBeRenewed(user)).thenReturn(true);

        assertRejected(refreshToken);
    }

    @Test
    void expiredForgedAndMissingRefreshTokensAreRejected() {
        ReflectionTestUtils.setField(jwtHelper, "refreshDayDuration", -1);
        assertRejected(jwtHelper.createRefreshToken(USERNAME, PASSWORD_HASH));
        assertRejected(JWT.create().withSubject(USERNAME).withClaim(PASSWORD_FINGERPRINT_CLAIM, "x")
                .sign(Algorithm.HMAC256("another-secret-another-secret-00")));
        assertRejected("not-a-token");
        assertThrows(UnAuthenticatedUserException.class, () -> resource.refresh("{}"));
    }

    @Test
    void loginWorksWithoutRefreshTokenWhenSecretIsNotConfigured() {
        String refreshToken = jwtHelper.createRefreshToken(USERNAME, PASSWORD_HASH);
        ReflectionTestUtils.setField(jwtHelper, "refreshSecret", "");
        jwtHelper.validateRefreshSecret();

        assertFalse(jwtHelper.isRefreshEnabled());
        assertRejected(refreshToken);
        resource.authenticate(CREDENTIALS, false);
        assertNull(serializedResponse().getRefreshToken());
    }

    @Test
    void shortSecretIsRefusedAtStartup() {
        ReflectionTestUtils.setField(jwtHelper, "refreshSecret", "too-short");

        assertThrows(IllegalArgumentException.class, jwtHelper::validateRefreshSecret);
    }

    private void grantPermission(String permission) {
        doReturn(List.of(new SimpleGrantedAuthority(permission))).when(user).getAuthorities();
    }

    private void assertRejected(String refreshToken) {
        assertThrows(UnAuthenticatedUserException.class, () -> resource.refresh(refreshBody(refreshToken)));
    }

    private String refreshBody(String refreshToken) {
        return "{\"refreshToken\":\"" + refreshToken + "\"}";
    }

    private CustomAuthenticatedUserData serializedResponse() {
        ArgumentCaptor<Object> response = ArgumentCaptor.forClass(Object.class);
        verify(serializer).serialize(response.capture());
        return (CustomAuthenticatedUserData) response.getValue();
    }
}
