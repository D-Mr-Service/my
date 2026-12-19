package com.exchange.dmr.cn.auth;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Base64;
import java.util.Locale;
import java.util.Set;

final class Avatar {
    static String normalize(String value) throws Exception {
        if (value.isEmpty()) return "";
        try {
            if (!value.startsWith("data:image/png;base64,") && !value.startsWith("data:image/jpeg;base64,"))
                throw AuthService.fail(400, "Only PNG/JPEG images are supported");
            byte[] b = Base64.getDecoder().decode(value.substring(value.indexOf(',') + 1));
            if (b.length > 200000) throw AuthService.fail(400, "Avatar exceeds 200 KB");
            try (var in = ImageIO.createImageInputStream(new ByteArrayInputStream(b))) {
                var it = ImageIO.getImageReaders(in);
                if (!it.hasNext()) throw AuthService.fail(400, "Invalid avatar format");
                var reader = it.next();
                try {
                    reader.setInput(in, true, true);
                    if (!Set.of("png", "jpeg", "jpg").contains(reader.getFormatName().toLowerCase(Locale.ROOT)))
                        throw AuthService.fail(400, "Invalid avatar format");
                    if (reader.getWidth(0) > 1024 || reader.getHeight(0) > 1024)
                        throw AuthService.fail(400, "Avatar dimensions exceed 1024 x 1024");
                    BufferedImage img = reader.read(0);
                    BufferedImage out = new BufferedImage(128, 128, BufferedImage.TYPE_INT_RGB);
                    var g = out.createGraphics();
                    try {
                        g.drawImage(img, 0, 0, 128, 128, null);
                    } finally {
                        g.dispose();
                    }
                    var buffer = new ByteArrayOutputStream();
                    ImageIO.write(out, "png", buffer);
                    return "data:image/png;base64," + Base64.getEncoder().encodeToString(buffer.toByteArray());
                } finally {
                    reader.dispose();
                }
            }
        } catch (AuthService.Failure e) {
            throw e;
        } catch (Exception e) {
            throw AuthService.fail(400, "Invalid avatar");
        }
    }
}
