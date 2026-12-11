package org.thehill.hill175.ui;

import io.nayuki.qrcodegen.QrCode;

/** Sends private QR pixels with a Bedrock form. Each color code describes one 2 by 2 tile. */
public final class BedrockSignInQr {
    static final String TITLE = "Hill School Sign In QR";
    static final String LARGE_TITLE = "Hill School Sign In QR Code";
    static final int SMALL_SIDE = 44;
    static final int LARGE_SIDE = 84;

    public record Panel(String title, String content) {}

    static Panel panel(String url) {
        return panel(url, TITLE, LARGE_TITLE, " the map in your hand or choose Copy sign-in link.");
    }

    public static Panel downloadPanel(String url) {
        return panel(url, "Personal Campus Download QR", "Personal Campus Download QR Code",
                " the QR code if visible, or choose Copy download link. Keep the link private. It expires after 15 minutes.");
    }

    private static Panel panel(String url, String smallTitle, String largeTitle, String instructions) {
        QrCode code = SignInQrMap.tryEncode(url);
        if (code == null || code.size > LARGE_SIDE) return null;
        boolean small = code.size <= SMALL_SIDE;
        int side = small ? SMALL_SIDE : LARGE_SIDE;
        int inset = (side - code.size) / 2;
        // The prefix anchors every substring lookup. Vanilla clients see ordinary instructions
        // because the color codes are reset before the rest of the visible text.
        StringBuilder body = new StringBuilder("Scan");
        for (int y = 0; y < side; y += 2) {
            for (int x = 0; x < side; x += 2) {
                int tile = 0;
                for (int bit = 0; bit < 4; bit++) {
                    if (code.getModule(x + bit % 2 - inset, y + bit / 2 - inset)) tile |= 1 << bit;
                }
                body.append('\u00a7').append(Character.forDigit(tile, 16));
            }
        }
        body.append("\u00a7r").append(InstructionText.bedrock(instructions, false));
        return new Panel(small ? smallTitle : largeTitle, body.toString());
    }

    private BedrockSignInQr() {}
}
