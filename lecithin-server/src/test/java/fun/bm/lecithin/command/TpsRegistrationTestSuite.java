package fun.bm.lecithin.command;

import fun.bm.lophine.command.CommandHolder;
import io.papermc.paper.threadedregions.commands.CommandServerHealth;
import me.earthme.luminol.commands.CommandRegister;
import me.earthme.luminol.commands.bar.BarCommand;
import org.junit.jupiter.api.Test;
import org.leavesmc.leaves.command.CommandUtils;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class TpsRegistrationTestSuite {
    @Test
    void keepsTheNonOverridableHealthCommandOutOfTheReloadRegistry() {
        assertFalse(new CommandServerHealth().canBeOverriden());

        // The bar command needs live player selectors, and permissions need a Bukkit server.
        try (var bars = mockConstruction(BarCommand.class);
             var permissions = mockStatic(CommandUtils.class);
             var holder = mockStatic(CommandHolder.class)) {
            CommandRegister.register();

            verify(bars.constructed().getFirst()).register();
            holder.verify(() -> CommandHolder.registerCommand(argThat(node -> "lecithin".equals(node.getLiteral()))));
            holder.verify(() -> CommandHolder.registerCommand(argThat(node -> "tps".equals(node.getLiteral()))), never());
        }
    }
}
