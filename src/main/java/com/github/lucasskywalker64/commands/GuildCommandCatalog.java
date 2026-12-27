package com.github.lucasskywalker64.commands;

import net.dv8tion.jda.api.interactions.commands.build.CommandData;

import java.util.List;
import java.util.Map;

public interface GuildCommandCatalog {

    List<CommandData> definitions();

    Map<String, String> commandIds(String guildId);
}
