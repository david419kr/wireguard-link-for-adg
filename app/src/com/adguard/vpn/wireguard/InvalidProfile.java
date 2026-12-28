// Copyright 2026 david419kr
// SPDX-License-Identifier: Apache-2.0
package com.adguard.vpn.wireguard;

import java.io.IOException;

/** Only localized, app-authored messages may be shown to the user. */
final class InvalidProfile extends IOException {
    InvalidProfile(String message) { super(message); }
}
