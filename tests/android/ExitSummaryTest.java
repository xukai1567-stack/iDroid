// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.xukai1567.idroid;

public class ExitSummaryTest {
    public static void main(String[] args) {
        String secret = "/private/user/Alice 192.0.2.4 0xaabbcc Serial=1234 https://private.invalid";
        String[] markers = {"", "guest breakpoint", "panic", "abort", "exits, status"};
        for (int i = 0; i < markers.length; i++)
            if (ExitSummary.category(secret + markers[i] + secret) != i) throw new AssertionError();
        if (ExitSummary.category(null) != 0) throw new AssertionError();
        System.out.println("ExitSummary OK");
    }
}
