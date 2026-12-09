package io.github.yitingzhiqi.trustscf.scf;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.yitingzhiqi.trustscf.scf.command.CommandExecutor;

/** A {@link CommandExecutor} mock that just runs the work, for service unit tests. */
public final class CommandsRunInline {

    private CommandsRunInline() {
    }

    public static CommandExecutor create() {
        CommandExecutor commands = mock(CommandExecutor.class);
        when(commands.execute(anyString(), anyString(), anyLong(), anyString(), any())).thenAnswer(inv -> {
            inv.getArgument(4, Runnable.class).run();
            return new CommandExecutor.Result(inv.getArgument(2, Long.class), false);
        });
        return commands;
    }
}
