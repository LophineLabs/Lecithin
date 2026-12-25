package net.minecraft.commands;

import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.FloatArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.RootCommandNode;
import io.netty.buffer.Unpooled;
import net.minecraft.SharedConstants;
import net.minecraft.commands.arguments.BooleanArgument;
import net.minecraft.commands.arguments.DoubleArgument;
import net.minecraft.commands.arguments.FloatArgument;
import net.minecraft.commands.arguments.IntegerArgument;
import net.minecraft.commands.arguments.LongArgument;
import net.minecraft.commands.arguments.SerializableArgument;
import net.minecraft.commands.arguments.StringArgument;
import net.minecraft.commands.suggestions.AskServer;
import net.minecraft.commands.suggestions.CustomSuggestion;
import net.minecraft.commands.suggestions.SuggestionContext;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundCommandsPacket;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.PermissionSetSupplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CommandPacketSerializationTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static RootCommandNode<SuggestionContext> roundTrip(RootCommandNode<SuggestionContext> root) {
        var packet = new ClientboundCommandsPacket(root, SuggestionBox.COMMAND_NODE_INSPECTOR);
        var buffer = new FriendlyByteBuf(Unpooled.buffer());
        try {
            ClientboundCommandsPacket.STREAM_CODEC.encode(buffer, packet);
            var decoded = ClientboundCommandsPacket.STREAM_CODEC.decode(buffer);
            assertFalse(buffer.isReadable());
            return SuggestionBox.fromPacket(decoded).dispatcher.getRoot();
        } finally {
            buffer.release();
        }
    }

    private static <T> void checkArgument(ArgumentType<T> raw, ArgumentType<T> expected) {
        var root = new RootCommandNode<SuggestionContext>();
        var node = RequiredArgumentBuilder.<SuggestionContext, T>argument("value", raw).build();
        root.addChild(node);
        var received = (ArgumentCommandNode<SuggestionContext, ?>) roundTrip(root).getChild("value");
        assertEquals(SerializableArgument.unwrapOrThrow(expected), SerializableArgument.unwrapOrThrow(received.getType()));
        assertSame(raw, node.getType());
        assertFalse(SuggestionBox.COMMAND_NODE_INSPECTOR.isRestricted(received));
    }

    @Test
    void mapsLatePrimitiveArgumentsWithoutChangingTheOriginalNodes() {
        checkArgument(StringArgumentType.string(), StringArgument.string());
        checkArgument(StringArgumentType.word(), StringArgument.word());
        checkArgument(StringArgumentType.greedyString(), StringArgument.greedyString());
        checkArgument(BoolArgumentType.bool(), BooleanArgument.bool());
        checkArgument(IntegerArgumentType.integer(1, 10), IntegerArgument.integer(1, 10));
        checkArgument(LongArgumentType.longArg(-12L, 45L), LongArgument.longArg(-12L, 45L));
        checkArgument(FloatArgumentType.floatArg(0.5F, 2.0F), FloatArgument.floatArg(0.5F, 2.0F));
        checkArgument(DoubleArgumentType.doubleArg(-1.25, 9.75), DoubleArgument.doubleArg(-1.25, 9.75));
    }

    @Test
    void preservesWrappedArgumentsRedirectsAndServerSuggestions() {
        var root = new RootCommandNode<SuggestionContext>();
        var target = RequiredArgumentBuilder.<SuggestionContext, String>argument("name", StringArgument.string())
            .suggests(AskServer.INSTANCE.toBrigadier()).build();
        root.addChild(target);
        root.addChild(LiteralArgumentBuilder.<SuggestionContext>literal("alias").redirect(target).build());
        var decoded = roundTrip(root);
        var copy = (ArgumentCommandNode<SuggestionContext, ?>) decoded.getChild("name");
        assertSame(copy, decoded.getChild("alias").getRedirect());
        assertSame(StringArgument.Quoted.INSTANCE, SerializableArgument.unwrapOrThrow(copy.getType()));
        assertSame(AskServer.INSTANCE, CustomSuggestion.unwrapOrThrow(copy.getCustomSuggestions()));
    }

    @Test
    void marksUnknownRequirementsRestrictedWithoutEvaluatingThem() {
        var root = new RootCommandNode<SuggestionContext>();
        var node = RequiredArgumentBuilder.<SuggestionContext, String>argument("value", StringArgumentType.word())
            .requires(source -> { throw new AssertionError("Cannot evaluate without the actual source"); }).build();
        root.addChild(node);
        var copy = roundTrip(root).getChild("value");
        assertTrue(SuggestionBox.COMMAND_NODE_INSPECTOR.isRestricted(copy));
        assertThrows(UnsupportedOperationException.class, () -> CommandBox.canNodeRun(node, mock(PermissionSetSupplier.class)));
    }

    @Test
    void rejectsUnknownTypesButIsolatesThePlayerUpdate() {
        var root = new RootCommandNode<SuggestionContext>();
        var custom = new ArgumentType<String>() {
            @Override
            public String parse(StringReader reader) {
                return reader.readUnquotedString();
            }
        };
        root.addChild(RequiredArgumentBuilder.<SuggestionContext, String>argument("value", custom).build());
        var failure = assertThrows(IllegalArgumentException.class,
            () -> new ClientboundCommandsPacket(root, SuggestionBox.COMMAND_NODE_INSPECTOR));
        assertTrue(failure.getMessage().contains(custom.getClass().getName()));
        var player = mock(ServerPlayer.class);
        when(player.getPlainTextName()).thenReturn("Alex");
        var logger = mock(Logger.class);
        assertNull(Commands.lecithinCommandPacket(player, root, logger));
        verify(logger).warn(contains("command tree"), eq("Alex"), eq(failure.getMessage()));
        assertNotNull(Commands.lecithinCommandPacket(player, new RootCommandNode<>(), logger));
        verifyNoMoreInteractions(logger);
    }

    @Test
    void isolatesOnlyExpectedFailuresAndDoesNotExposeCallbackInput() {
        var root = new RootCommandNode<SuggestionContext>();
        var node = LiteralArgumentBuilder.<SuggestionContext>literal("probe").build();
        root.addChild(node);
        var player = mock(ServerPlayer.class);
        when(player.getPlainTextName()).thenReturn("Alex");
        var logger = mock(Logger.class);
        var unsupported = new UnsupportedOperationException("private input");
        var broken = new IllegalStateException("unexpected failure");
        var invalid = spy(root);
        doThrow(unsupported).doThrow(broken).when(invalid).getChildren();
        assertNull(Commands.lecithinCommandPacket(player, invalid, logger));
        verify(logger).warn(contains("command tree"), eq("Alex"), eq("UnsupportedOperationException"));
        assertSame(broken, assertThrows(IllegalStateException.class,
            () -> Commands.lecithinCommandPacket(player, invalid, logger)));
    }
}
