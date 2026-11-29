package io.cascade.compiler.fir

import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.extensions.FirDeclarationGenerationExtension

/**
 * Generates deterministic factory descriptors for @Cascade functions so external DI frameworks
 * (such as Metro, Dagger, or Koin) can bind @Cascade nodes via a thin adapter without coupling
 * the core compiler plugin to any DI library.
 */
internal class FirCascadeDescriptorGenerator(session: FirSession) : FirDeclarationGenerationExtension(session)
