package com.cartpvp;

import net.minecraft.client.KeyMapping;
import net.minecraft.resources.Identifier;

/** Satu kategori keybind untuk semua fitur. */
final class Keys {
    static final KeyMapping.Category CATEGORY = KeyMapping.Category.register(
            Identifier.fromNamespaceAndPath("autocartpvp", "main"));

    private Keys() {
    }
}
