package io.github.firechart.validator.test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.firechart.validator.LenientValidationService.LenientIgLoader;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.hl7.fhir.utilities.npm.IPackageCacheManager;
import org.junit.jupiter.api.Test;

public class LenientIgLoaderTests {

    /// A package that the package cache refuses (here as the library refuses an invalid one) is
    /// left out instead of failing the load, and is not fetched again when another package asks
    /// for it.
    @Test
    public void loadIg_packageThatCannotBeLoaded_isLeftOutAndFetchedOnce() {
        var fetches = new AtomicInteger();
        var packageCache = (IPackageCacheManager) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {IPackageCacheManager.class}, (proxy, method, args) -> {
                    fetches.incrementAndGet();
                    throw new IOException("Refusing to load the package " + args[0]
                            + " - it has more than one file named package/other/HEAD");
                });
        // The context is only used once a package has been read, which never happens here.
        var loader = new LenientIgLoader(packageCache, null, "4.0.1", false);

        assertDoesNotThrow(() -> loader.loadIg(new ArrayList<>(), new HashMap<>(), "broken.package#1.0.0", false));
        assertDoesNotThrow(() -> loader.loadIg(new ArrayList<>(), new HashMap<>(), "broken.package#1.0.0", false));
        assertDoesNotThrow(() -> loader.loadIg(new ArrayList<>(), new HashMap<>(), "other.package#2.0.0", false));

        assertEquals(List.of("broken.package#1.0.0", "other.package#2.0.0"), List.copyOf(loader.getFailedPackages()));
        assertEquals(2, fetches.get());
        assertEquals(Set.of("broken.package#1.0.0", "other.package#2.0.0"), loader.getFailedPackages());
    }
}
