package io.github.firechart.validator;

import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.hl7.fhir.model.core.ImplementationGuide;
import org.hl7.fhir.services.renderers.RendererFactory;
import org.hl7.fhir.standalone.context.SimpleWorkerContext;
import org.hl7.fhir.utilities.ByteProvider;
import org.hl7.fhir.utilities.VersionUtilities;
import org.hl7.fhir.utilities.npm.IPackageCacheManager;
import org.hl7.fhir.validation.IgLoader;
import org.hl7.fhir.validation.ValidationEngine;
import org.hl7.fhir.validation.service.ValidationService;

/// A {@link ValidationService} whose engine starts even if a FHIR package cannot be loaded.
///
/// The service of the library gives up on the first package that fails: one that the registry
/// does not have, one that cannot be downloaded, or one that the library refuses as invalid. That
/// would keep the whole application from starting, also when the package is only a dependency of
/// a configured one. Here such a package is logged and left out, and the engine is built from the
/// packages that did load. Resources that need the definitions of a package that was left out are
/// then reported by the validator as it reports any unknown profile or code system.
///
/// The FHIR core definitions are not loaded here; without them there is no engine, and that
/// still fails the startup.
@Slf4j
public class LenientValidationService extends ValidationService {

    public LenientValidationService(RendererFactory rendererFactory) {
        super(rendererFactory);
    }

    /// As in the library (the same packages in the same order), but with a loader that leaves out
    /// the packages that fail.
    @Override
    protected void loadIgsAndExtensions(ValidationEngine validationEngine, List<String> igs, boolean isRecursive)
            throws IOException {
        var igLoader = new LenientIgLoader(
                validationEngine.getPcm(),
                validationEngine.getContext(),
                validationEngine.getVersion(),
                validationEngine.isDebug());
        igLoader.loadIg(validationEngine.getIgs(), validationEngine.getBinaries(), "hl7.terminology", false);
        if (!VersionUtilities.isR5Ver(validationEngine.getContext().getFHIRVersion())) {
            igLoader.loadIg(validationEngine.getIgs(), validationEngine.getBinaries(), "hl7.fhir.uv.extensions", false);
        }
        for (String src : igs) {
            igLoader.loadIg(validationEngine.getIgs(), validationEngine.getBinaries(), src, isRecursive);
        }
        log.info("  Package Summary: {}", validationEngine.getContext().loadedPackageSummary());
        if (!igLoader.getFailedPackages().isEmpty()) {
            log.warn(
                    "{} FHIR package(s) could not be loaded and are left out: {}",
                    igLoader.getFailedPackages().size(),
                    igLoader.getFailedPackages());
        }
    }

    /// An {@link IgLoader} that logs a package it cannot load instead of throwing.
    ///
    /// The library loads the dependencies of a package through this same method, so a dependency
    /// that fails is left out on its own: the package that asked for it, and its other
    /// dependencies, are still loaded.
    public static class LenientIgLoader extends IgLoader {

        private final Set<String> failedPackages = new LinkedHashSet<>();

        public LenientIgLoader(
                IPackageCacheManager packageCacheManager, SimpleWorkerContext context, String version, boolean debug) {
            super(packageCacheManager, context, version, debug);
        }

        @Override
        public void loadIg(
                List<ImplementationGuide> igs, Map<String, ByteProvider> binaries, String src, boolean recursive) {
            if (failedPackages.contains(src)) {
                // Several packages can depend on the same one; it is fetched and reported once.
                return;
            }
            try {
                super.loadIg(igs, binaries, src, recursive);
            } catch (Exception e) {
                failedPackages.add(src);
                log.error("Could not load the FHIR package {}; it is left out", src, e);
            }
        }

        /// The packages that could not be loaded, in the order in which they failed.
        public Set<String> getFailedPackages() {
            return Collections.unmodifiableSet(failedPackages);
        }
    }
}
