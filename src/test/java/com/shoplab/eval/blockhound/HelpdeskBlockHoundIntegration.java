package com.shoplab.eval.blockhound;

import java.util.Map;
import reactor.blockhound.BlockHound;
import reactor.blockhound.integration.BlockHoundIntegration;

/**
 * Allowances of the blocking-call detector: each one names the exact class and method and says why it is accepted.
 * Never allow a whole package or a wildcard (specs/LAB-111, research R6), and nothing from {@code java.sql},
 * {@code javax.sql} or the PostgreSQL JDBC driver: the production path of the history is reactive (ADR-0041), and the
 * JDBC adapters kept for {@code shoplab.persistence.mode=jdbc} run on the elastic scheduler, where blocking is allowed.
 *
 * <ul>
 * <li>{@code MimeTypeUtils#generateMultipartBoundary}: Spring draws the boundary of a multipart body from a secure
 * random.</li>
 * <li>{@code JvmBuiltInsPackageFragmentProvider#findPackage}: the model gateway client (openai-java) used Kotlin
 * reflection to read the request on its first call, and kotlin-reflect then loads its built-in metadata from its own
 * jar, once per JVM (LAB-84). It is a one-time read of a classpath resource, not I/O that grows with load; it is kept
 * from LAB-84 and is not about JDBC.</li>
 * <li>{@code NativePRNG$RandomIO#implNextBytes}: on Linux the JDK draws secure random bytes from {@code /dev/urandom}
 * (a {@code FileInputStream#readBytes}), and the code that runs on an event loop asks for them: the SCRAM client of
 * {@code r2dbc-postgresql} while it authenticates a new connection, and {@code UUID.randomUUID} in the request filter.
 * It is one short read of the operating system, it cannot be moved out of those callers, and it does not happen on
 * Windows, so a local run never shows it and the CI always does (specs/LAB-135-reactive-persistence-testing). It is
 * the one exact method of the JDK that does the read.</li>
 * </ul>
 */
public class HelpdeskBlockHoundIntegration implements BlockHoundIntegration {

    /** Exact class to exact method that may block; the reasons are in the class comment. */
    static final Map<String, String> ALLOWED_BLOCKING_CALLS = Map.of(
            "org.springframework.util.MimeTypeUtils", "generateMultipartBoundary",
            "kotlin.reflect.jvm.internal.impl.builtins.jvm.JvmBuiltInsPackageFragmentProvider", "findPackage",
            "sun.security.provider.NativePRNG$RandomIO", "implNextBytes");

    @Override
    public void applyTo(BlockHound.Builder builder) {
        ALLOWED_BLOCKING_CALLS.forEach(builder::allowBlockingCallsInside);
    }
}
