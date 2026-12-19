package app.sloi.map;

import android.content.Intent;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public final class InstalledExtensionsTest {
    @Test public void acceptsOnlyNamedAssetsForTheMatchingExtension() {
        var worker = InstalledExtensions.AssetRequest.parse("wind/1-1760000000000/wind-field.js");
        assertEquals(InstalledExtensions.Extension.WIND, worker.extension());
        assertEquals("1-1760000000000", worker.stamp());
        assertEquals("wind-field.js", worker.file());
        assertEquals("text/javascript", worker.mimeType());

        var stylesheet = InstalledExtensions.AssetRequest.parse("skate/1-1760000000000/skate.css");
        assertEquals(InstalledExtensions.Extension.SKATE, stylesheet.extension());
        assertEquals("text/css", stylesheet.mimeType());

        for (String invalid : new String[] {
            null, "", "other/1-1/skate.js", "wind/1-1/skate.js", "skate/1-1/wind-field.js",
            "wind/1-1/private.js", "wind//wind.js", "wind/0-1/wind.js", "wind/0001-1/wind.js",
            "wind/no-version/wind.js", "wind/1-1/../wind.js", "../1-1/skate.js", "wind/1-1//wind.js",
            "wind/1-1/%77ind.js", "wind/1-1/%2e%2e%2fwind.js", "wind/1-1/wind.js?query",
            "wind/1-1/wind.js#fragment", "wind/1-1/wind.js/", "wind/1-1/wind.js\n",
        }) assertNull(invalid, InstalledExtensions.AssetRequest.parse(invalid));
    }

    @Test public void reservesOnlyTheExtensionPath() {
        assertTrue(InstalledExtensions.ownsPath("/extensions"));
        assertTrue(InstalledExtensions.ownsPath("/extensions/"));
        assertTrue(InstalledExtensions.ownsPath("/extensions/wind/1-1/wind.js"));
        assertFalse(InstalledExtensions.ownsPath("/extensions-elsewhere/wind.js"));
        assertFalse(InstalledExtensions.ownsPath("/assets/modules/wind.js"));
    }

    @Test public void updatesWaitForPackageReplacementToFinish() {
        assertTrue(InstalledExtensions.isPackageChange(Intent.ACTION_PACKAGE_ADDED, "app.sloi.wind", false));
        assertTrue(InstalledExtensions.isPackageChange(Intent.ACTION_PACKAGE_REMOVED, "app.sloi.skate", false));
        assertTrue(InstalledExtensions.isPackageChange(Intent.ACTION_PACKAGE_CHANGED, "app.sloi.wind", false));
        assertTrue(InstalledExtensions.isPackageChange(Intent.ACTION_PACKAGE_REPLACED, "app.sloi.skate", true));
        assertFalse(InstalledExtensions.isPackageChange(Intent.ACTION_PACKAGE_ADDED, "app.sloi.wind", true));
        assertFalse(InstalledExtensions.isPackageChange(Intent.ACTION_PACKAGE_REMOVED, "app.sloi.skate", true));
        assertFalse(InstalledExtensions.isPackageChange(Intent.ACTION_PACKAGE_REPLACED, "app.sloi.skate.fake", true));
        assertFalse(InstalledExtensions.isPackageChange(Intent.ACTION_PACKAGE_REPLACED, "app.sloi.%77ind", true));
        assertFalse(InstalledExtensions.isPackageChange(Intent.ACTION_VIEW, "app.sloi.skate", false));
    }

    @Test public void acceptsAssetAtTheByteLimit() throws IOException {
        byte[] atLimit = new byte[InstalledExtensions.MAX_ASSET_BYTES];
        atLimit[0] = 1;
        atLimit[atLimit.length - 1] = 2;
        assertArrayEquals(atLimit, InstalledExtensions.readAsset(new ByteArrayInputStream(atLimit)));
    }

    @Test(expected = IOException.class) public void rejectsAssetOverTheByteLimit() throws IOException {
        byte[] overLimit = new byte[InstalledExtensions.MAX_ASSET_BYTES + 1];
        InstalledExtensions.readAsset(new ByteArrayInputStream(overLimit));
    }
}
