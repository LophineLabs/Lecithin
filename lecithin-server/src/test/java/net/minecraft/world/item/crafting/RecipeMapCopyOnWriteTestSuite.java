package net.minecraft.world.item.crafting;

import ca.spottedleaf.moonrise.common.util.TickThread;
import io.papermc.paper.potion.PaperPotionBrewer;
import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedPlayerList;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.Items;
import org.bukkit.craftbukkit.inventory.RecipeIterator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Region threads read recipes while a plugin edits them from another owner. A reader must keep walking
 * what it started with, and an edit must never be visible half done.
 */
@Timeout(60)
class RecipeMapCopyOnWriteTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static RecipeHolder<?> holder(String name) {
        ResourceKey<Recipe<?>> key = ResourceKey.create(Registries.RECIPE, Identifier.fromNamespaceAndPath("test", name));
        return new RecipeHolder<>(key, new ShapelessRecipe(new Recipe.CommonInfo(true),
                new CraftingRecipe.CraftingBookInfo(CraftingBookCategory.MISC, ""),
                new ItemStackTemplate(Items.STICK), List.of(Ingredient.of(Items.DEAD_BUSH))));
    }

    /** The Bukkit view of a real recipe needs bound item components, which a bootstrap alone does not provide. */
    private static RecipeHolder<?> mocked(String name, RecipeType<?> type) {
        Class<? extends Recipe<?>> kind = type == RecipeType.BREWING ? BrewingRecipe.class : ShapelessRecipe.class;
        Recipe<?> recipe = mock(kind, withSettings().stubOnly());
        doReturn(type).when(recipe).getType();
        doReturn(mock(org.bukkit.inventory.ShapelessRecipe.class)).when(recipe).toBukkitRecipe(any());
        return new RecipeHolder<>(ResourceKey.create(Registries.RECIPE, Identifier.fromNamespaceAndPath("test", name)), recipe);
    }

    private static void assertIndexesAgree(RecipeMap map) {
        Set<Object> byKey = new HashSet<>();
        for (RecipeHolder<?> recipe : map.byKey.values()) byKey.add(recipe.id());
        Set<Object> byType = new HashSet<>();
        for (RecipeHolder<?> recipe : map.byType.values()) byType.add(recipe.id());
        assertEquals(byKey, byType, "a recipe is in one index and not in the other");
    }

    @Test
    void aReaderKeepsIteratingAcrossAnAdd() {
        RecipeMap map = RecipeMap.createEmpty();
        map.addRecipe(holder("a"));
        map.addRecipe(holder("b"));

        var iterator = map.byType(RecipeType.CRAFTING).iterator();
        iterator.next();
        map.addRecipe(holder("c"));

        assertDoesNotThrow(iterator::next, "this next() is the crash: LinkedHashMultimap's iterator saw the change");
        assertEquals(3, map.byType(RecipeType.CRAFTING).size(), "a reader that starts later sees the new recipe");
    }

    @Test
    void aReaderKeepsIteratingAcrossARemove() {
        RecipeMap map = RecipeMap.createEmpty();
        RecipeHolder<?> first = holder("a");
        map.addRecipe(first);
        map.addRecipe(holder("b"));

        var iterator = map.byType(RecipeType.CRAFTING).iterator();
        iterator.next();
        assertTrue(map.removeRecipe(first.id()));

        assertDoesNotThrow(iterator::next);
        assertEquals(1, map.byType(RecipeType.CRAFTING).size());
        assertNull(map.byKey(first.id()));
    }

    @Test
    void readersSurviveARealWriter() throws Exception {
        RecipeMap map = RecipeMap.createEmpty();
        for (int index = 0; index < 256; index++) map.addRecipe(holder("base_" + index));

        var stop = new AtomicBoolean();
        var failure = new AtomicReference<Throwable>();
        List<Thread> readers = new ArrayList<>();
        for (int reader = 0; reader < 4; reader++) {
            Thread thread = new Thread(() -> {
                try {
                    while (!stop.get()) map.byType(RecipeType.CRAFTING).stream().reduce((first, second) -> second);
                } catch (Throwable problem) {
                    failure.set(problem);
                }
            });
            thread.start();
            readers.add(thread);
        }
        for (int index = 0; index < 2_000 && failure.get() == null; index++) {
            RecipeHolder<?> added = holder("storm_" + index);
            map.addRecipe(added);
            map.removeRecipe(added.id());
        }
        stop.set(true);
        for (Thread thread : readers) thread.join();

        assertNull(failure.get(), () -> "reader failed: " + failure.get());
        assertEquals(256, map.byType(RecipeType.CRAFTING).size());
    }

    @Test
    void runtimeRecipesKeepTheirInsertionOrder() {
        RecipeMap map = RecipeMap.createEmpty();
        map.addRecipe(holder("a"));
        map.addRecipe(holder("b"));
        map.addRecipe(holder("c"));

        var names = map.byType(RecipeType.CRAFTING).stream().map(recipe -> recipe.id().identifier().getPath()).toList();

        assertEquals(List.of("a", "b", "c"), names, "getRecipeFor prioritises runtime recipes by insertion order");
    }

    @Test
    void aDuplicateStillFails() {
        RecipeMap map = RecipeMap.createEmpty();
        map.addRecipe(holder("a"));

        assertThrows(IllegalStateException.class, () -> map.addRecipe(holder("a")));
        assertEquals(1, map.byType(RecipeType.CRAFTING).size());
    }

    @Test
    void removingAnUnknownRecipeChangesNothing() {
        RecipeMap map = RecipeMap.createEmpty();
        var before = map.byType;

        assertFalse(map.removeRecipe(holder("missing").id()));
        assertSame(before, map.byType);
    }

    @Test
    void theSharedEmptyMapStaysEmpty() {
        assertThrows(UnsupportedOperationException.class, () -> RecipeMap.EMPTY.addRecipe(holder("a")));
        assertTrue(RecipeMap.EMPTY.values().isEmpty());
    }

    @Test
    void resettingPotionMixesDoesNotSplitTheIndexesOfARecipeAddedMeanwhile() throws Exception {
        RecipeMap map = RecipeMap.createEmpty();
        RecipeManager manager = mock(RecipeManager.class, withSettings().stubOnly());
        manager.recipes = map;
        MinecraftServer server = mock(MinecraftServer.class, withSettings().stubOnly());
        when(server.getRecipeManager()).thenReturn(manager);
        when(server.registryAccess()).thenReturn(mock(RegistryAccess.Frozen.class, withSettings().stubOnly()));
        PaperPotionBrewer brewer = new PaperPotionBrewer(server);
        List<RecipeHolder<?>> mixes = new ArrayList<>();
        for (int index = 0; index < 64; index++) mixes.add(mocked("mix_" + index, RecipeType.BREWING));

        int rounds = 2_000;
        var failure = new AtomicReference<Throwable>();
        var start = new CyclicBarrier(2);
        var end = new CyclicBarrier(2, () -> {
            try {
                assertIndexesAgree(map);
            } catch (Throwable problem) {
                failure.compareAndSet(null, problem);
            }
            for (RecipeHolder<?> recipe : List.copyOf(map.byKey.values())) map.removeRecipe(recipe.id());
            map.byType.clear();
        });
        Thread reset = new TickThread(() -> {
            try {
                for (int round = 0; round < rounds; round++) {
                    for (int index = 0; index < 32; index++) map.addRecipe(mixes.get(index));
                    start.await();
                    brewer.resetPotionMixes();
                    end.await();
                }
            } catch (Throwable problem) {
                failure.compareAndSet(null, problem);
                start.reset();
                end.reset();
            }
        }, "potion reset");
        Thread add = new TickThread(() -> {
            try {
                for (int round = 0; round < rounds; round++) {
                    start.await();
                    for (int index = 32; index < 64; index++) map.addRecipe(mixes.get(index));
                    end.await();
                }
            } catch (Throwable problem) {
                failure.compareAndSet(null, problem);
                start.reset();
                end.reset();
            }
        }, "potion add");
        reset.start();
        add.start();
        reset.join();
        add.join();

        assertNull(failure.get(), () -> "reset and add interleaved: " + failure.get());
    }

    @Test
    void aSnapshotReaderKeepsIteratingAcrossEdits() {
        RecipeMap map = RecipeMap.createEmpty();
        RecipeHolder<?> first = holder("a");
        map.addRecipe(first);
        map.addRecipe(holder("b"));

        var matching = map.snapshot().byType(RecipeType.CRAFTING).iterator();
        var values = map.values().iterator();
        matching.next();
        values.next();
        map.addRecipe(holder("c"));
        map.removeRecipe(first.id());

        assertDoesNotThrow(matching::next);
        assertDoesNotThrow(values::next);
        assertFalse(matching.hasNext());
        assertFalse(values.hasNext());
        assertEquals(List.copyOf(map.values()), List.copyOf(map.byType(RecipeType.CRAFTING)));
    }

    @Test
    void everyReadPathSurvivesARealWriter() throws Exception {
        RecipeMap map = RecipeMap.createEmpty();
        for (int index = 0; index < 256; index++) map.addRecipe(holder("base_" + index));

        var stop = new AtomicBoolean();
        var failure = new AtomicReference<Throwable>();
        List<Runnable> reads = List.of(
                () -> map.byType(RecipeType.CRAFTING).forEach(recipe -> assertNotNull(recipe.id())),
                () -> map.snapshot().byType(RecipeType.CRAFTING).forEach(recipe -> assertNotNull(recipe.id())),
                () -> map.values().forEach(recipe -> assertNotNull(recipe.id())));
        List<Thread> readers = new ArrayList<>();
        for (Runnable read : reads) {
            Thread thread = new Thread(() -> {
                try {
                    while (!stop.get()) read.run();
                } catch (Throwable problem) {
                    failure.set(problem);
                }
            });
            thread.start();
            readers.add(thread);
        }
        for (int index = 0; index < 2_000 && failure.get() == null; index++) {
            RecipeHolder<?> added = holder("storm_" + index);
            map.addRecipe(added);
            map.removeRecipe(added.id());
        }
        stop.set(true);
        for (Thread thread : readers) thread.join();

        assertNull(failure.get(), () -> "reader failed: " + failure.get());
        assertIndexesAgree(map);
    }

    @Test
    void readersNeverSeeATypeHalfReplaced() throws Exception {
        RecipeMap map = RecipeMap.createEmpty();
        List<RecipeHolder<?>> mixes = new ArrayList<>();
        for (int index = 0; index < 32; index++) mixes.add(mocked("mix_" + index, RecipeType.BREWING));
        map.addRecipe(holder("crafting"));
        map.replaceRecipes(RecipeType.BREWING, mixes);

        var stop = new AtomicBoolean();
        var smallest = new AtomicInteger(Integer.MAX_VALUE);
        Thread reader = new Thread(() -> {
            while (!stop.get()) smallest.accumulateAndGet(map.byType(RecipeType.BREWING).size(), Math::min);
        });
        reader.start();
        for (int round = 0; round < 5_000; round++) map.replaceRecipes(RecipeType.BREWING, mixes);
        while (smallest.get() == Integer.MAX_VALUE) Thread.onSpinWait();
        stop.set(true);
        reader.join();

        assertEquals(32, smallest.get());
        assertEquals(1, map.byType(RecipeType.CRAFTING).size(), "other types are untouched");
        assertIndexesAgree(map);
    }

    @Test
    void aRefusedReplacementChangesNothing() {
        RecipeMap map = RecipeMap.createEmpty();
        map.addRecipe(holder("taken"));
        map.addRecipe(mocked("mix", RecipeType.BREWING));
        var before = map.snapshot();

        assertThrows(IllegalStateException.class, () -> map.replaceRecipes(RecipeType.BREWING, List.of(mocked("taken", RecipeType.BREWING))));
        assertThrows(IllegalArgumentException.class, () -> map.replaceRecipes(RecipeType.BREWING, List.of(holder("other"))));

        assertSame(before, map.snapshot());
        assertIndexesAgree(map);
    }

    private interface IteratorCase {
        void run(RecipeMap map, RecipeIterator iterator, DedicatedPlayerList players);
    }

    private static void withIterator(RecipeMap map, IteratorCase test) throws Exception {
        RecipeManager manager = mock(RecipeManager.class);
        manager.recipes = map;
        when(manager.removeRecipe(any(RecipeHolder.class))).thenAnswer(call -> map.removeRecipe(call.<RecipeHolder<?>>getArgument(0)));
        DedicatedPlayerList players = mock(DedicatedPlayerList.class);
        MinecraftServer server = mock(MinecraftServer.class);
        when(server.getRecipeManager()).thenReturn(manager);
        when(server.getPlayerList()).thenReturn(players);

        Field instance = MinecraftServer.class.getDeclaredField("SERVER");
        instance.setAccessible(true);
        Object previous = instance.get(null);
        instance.set(null, server);
        try {
            test.run(map, new RecipeIterator(), players);
        } finally {
            instance.set(null, previous);
        }
    }

    private static List<String> names(RecipeMap map) {
        return map.values().stream().map(recipe -> recipe.id().identifier().getPath()).toList();
    }

    @Test
    void theBukkitIteratorWalksWhatItStartedWith() throws Exception {
        RecipeMap recipes = RecipeMap.createEmpty();
        for (String name : List.of("a", "b", "c")) recipes.addRecipe(mocked(name, RecipeType.CRAFTING));

        withIterator(recipes, (map, iterator, players) -> {
            iterator.next();
            iterator.remove();
            map.addRecipe(mocked("d", RecipeType.CRAFTING));

            assertDoesNotThrow(iterator::next);
            assertDoesNotThrow(iterator::next);
            assertFalse(iterator.hasNext(), "a recipe added after the iterator was created is not part of its walk");
            assertEquals(List.of("b", "c", "d"), names(map));
            verify(players, never()).reloadRecipes(); // the manager tells players
        });
    }

    @Test
    void theBukkitIteratorDoesNotRemoveARecipeThatReplacedItsOwn() throws Exception {
        RecipeMap recipes = RecipeMap.createEmpty();
        recipes.addRecipe(mocked("a", RecipeType.CRAFTING));

        withIterator(recipes, (map, iterator, players) -> {
            iterator.next();
            RecipeHolder<?> newer = mocked("a", RecipeType.CRAFTING);
            map.removeRecipe(newer.id());
            map.addRecipe(newer);

            iterator.remove();

            assertSame(newer.value(), map.byKey(newer.id()).value());
            assertIndexesAgree(map);
        });
    }
}
