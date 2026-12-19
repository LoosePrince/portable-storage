package com.portablestorage;

import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;

/** Bind vanilla item components once per test JVM, before any test constructs a stack. */
public abstract class MinecraftTest {
    protected static final RegistryAccess registry;

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var lookup = VanillaRegistries.createWorldLookup();
        for (var pending : BuiltInRegistries.DATA_COMPONENT_INITIALIZERS.build(lookup)) pending.apply();
        registry = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
    }
}
