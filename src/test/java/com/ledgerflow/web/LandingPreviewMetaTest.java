package com.ledgerflow.web;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Link-preview regression: the landing page shipped with no Open Graph or
 * Twitter Card tags, so LinkedIn's Post Inspector detected no title,
 * description or image. The tags and the preview image must stay in the
 * static landing page (crawlers do not run JavaScript).
 */
class LandingPreviewMetaTest {

    @Test
    void landingPageCarriesOpenGraphAndTwitterPreviewTags() throws Exception {
        String html;
        try (InputStream in = getClass().getResourceAsStream("/static/index.html")) {
            assertNotNull(in, "static/index.html missing from classpath");
            html = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        for (String required : new String[] {
                "rel=\"canonical\" href=\"https://ledgerflow.antideploy.app/\"",
                "property=\"og:type\" content=\"website\"",
                "property=\"og:site_name\" content=\"LedgerFlow\"",
                "property=\"og:title\"",
                "property=\"og:description\"",
                "property=\"og:url\" content=\"https://ledgerflow.antideploy.app/\"",
                "property=\"og:image\" content=\"https://ledgerflow.antideploy.app/og-image.png\"",
                "property=\"og:image:width\" content=\"1200\"",
                "property=\"og:image:height\" content=\"630\"",
                "property=\"og:image:alt\"",
                "name=\"twitter:card\" content=\"summary_large_image\"",
                "name=\"twitter:title\"",
                "name=\"twitter:description\"",
                "name=\"twitter:image\" content=\"https://ledgerflow.antideploy.app/og-image.png\""}) {
            assertTrue(html.contains(required), "index.html missing: " + required);
        }
    }

    @Test
    void previewImageExistsInStaticAssets() throws Exception {
        try (InputStream in = getClass().getResourceAsStream("/static/og-image.png")) {
            assertNotNull(in, "static/og-image.png missing from classpath");
            byte[] head = in.readNBytes(8);
            // PNG magic bytes.
            assertTrue(head.length == 8
                    && (head[0] & 0xFF) == 0x89 && head[1] == 'P'
                    && head[2] == 'N' && head[3] == 'G',
                "og-image.png is not a PNG");
        }
    }
}
