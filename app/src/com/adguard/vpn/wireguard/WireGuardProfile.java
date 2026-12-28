// Copyright 2026 david419kr
// SPDX-License-Identifier: Apache-2.0

package com.adguard.vpn.wireguard;

import com.wireguard.config.Config;
import com.wireguard.config.BadConfigException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Secrets stay in memory or the encrypted profile store; never stringify a profile. */
public final class WireGuardProfile {
    public final String id;
    public final String name;
    public final String config;

    public WireGuardProfile(String id, String name, String config) {
        this.id = id;
        this.name = name;
        this.config = config;
    }

    public Config parsed() throws IOException {
        try {
            return Config.parse(new ByteArrayInputStream(config.getBytes(StandardCharsets.UTF_8)));
        } catch (BadConfigException invalid) {
            // Never propagate exception text, configuration values or the original cause.
            switch (invalid.getLocation()) {
                case PRIVATE_KEY: throw new InvalidProfile(UiText.t("개인키(PrivateKey)가 없거나 형식이 올바르지 않습니다."));
                case PUBLIC_KEY: throw new InvalidProfile(UiText.t("공개키(PublicKey)가 없거나 형식이 올바르지 않습니다."));
                case PRE_SHARED_KEY: throw new InvalidProfile(UiText.t("사전 공유 키(PresharedKey) 형식이 올바르지 않습니다."));
                default: break;
            }
            if (invalid.getReason() == BadConfigException.Reason.UNKNOWN_ATTRIBUTE
                    || invalid.getReason() == BadConfigException.Reason.UNKNOWN_SECTION)
                throw new InvalidProfile(UiText.t("지원하지 않는 WireGuard 설정 항목이 있습니다."));
            throw new InvalidProfile(UiText.t("유효한 WireGuard 설정이 아닙니다."));
        } catch (Exception ignored) {
            throw new InvalidProfile(UiText.t("유효한 WireGuard 설정이 아닙니다."));
        }
    }
}
