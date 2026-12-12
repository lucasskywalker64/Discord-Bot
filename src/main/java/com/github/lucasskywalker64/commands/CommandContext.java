package com.github.lucasskywalker64.commands;

import java.util.UUID;

public record CommandContext(String guildId, String actorId, UUID enrollment) {
}
