/*
 * This file is part of Baritone.
 *
 * Baritone is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Baritone is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Baritone.  If not, see <https://www.gnu.org/licenses/>.
 */

package baritone.command;

import baritone.api.command.argparser.IArgParser;
import baritone.api.command.argument.ICommandArgument;
import baritone.api.command.datatypes.ForDirection;
import baritone.api.command.exception.CommandException;
import baritone.command.argparser.ArgParserManager;
import baritone.command.argument.ArgConsumer;
import baritone.command.argument.CommandArguments;
import net.minecraft.core.Direction;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;

public class ArgConsumerAndParserTest {

    @Test
    public void peekDatatypeForMethodsParseWithoutMutatingOrRecursing() throws CommandException {
        ArgConsumer consumer = new ArgConsumer(null, CommandArguments.from("north rest"));

        // Instance overloads
        assertEquals(Direction.NORTH, consumer.peekDatatypeFor(ForDirection.INSTANCE));
        assertEquals(Direction.NORTH, consumer.peekDatatypeForOrDefault(ForDirection.INSTANCE, Direction.UP));
        assertEquals(Direction.NORTH, consumer.peekDatatypeForOrNull(ForDirection.INSTANCE));

        // Legacy Class<D> overloads
        assertEquals(Direction.NORTH, consumer.peekDatatypeFor(ForDirection.class));
        assertEquals(Direction.NORTH, consumer.peekDatatypeForOrDefault(ForDirection.class, Direction.UP));
        assertEquals(Direction.NORTH, consumer.peekDatatypeForOrNull(ForDirection.class));

        // Consumer state must remain completely unmutated
        assertFalse(consumer.hasConsumed());
        assertEquals(2, consumer.getArgs().size());
        assertEquals("north", consumer.peekString());

        // Invalid input returns default / null cleanly without mutating
        ArgConsumer invalid = new ArgConsumer(null, CommandArguments.from("not_a_direction"));
        assertEquals(Direction.DOWN, invalid.peekDatatypeForOrDefault(ForDirection.INSTANCE, Direction.DOWN));
        assertNull(invalid.peekDatatypeForOrNull(ForDirection.INSTANCE));
        assertEquals(Direction.DOWN, invalid.peekDatatypeForOrDefault(ForDirection.class, Direction.DOWN));
        assertNull(invalid.peekDatatypeForOrNull(ForDirection.class));
        assertFalse(invalid.hasConsumed());
        assertEquals(1, invalid.getArgs().size());
    }

    private static final class CustomType {
        final String label;

        CustomType(String label) {
            this.label = label;
        }
    }

    @Test
    public void argParserManagerPrefersNewlyRegisteredParsers() throws CommandException {
        IArgParser.Stateless<CustomType> olderStateless = new IArgParser.Stateless<>() {
            @Override
            public Class<CustomType> getTarget() {
                return CustomType.class;
            }

            @Override
            public CustomType parseArg(ICommandArgument arg) {
                return new CustomType("old:" + arg.getValue());
            }
        };
        IArgParser.Stateless<CustomType> newerStateless = new IArgParser.Stateless<>() {
            @Override
            public Class<CustomType> getTarget() {
                return CustomType.class;
            }

            @Override
            public CustomType parseArg(ICommandArgument arg) {
                return new CustomType("new:" + arg.getValue());
            }
        };
        IArgParser.Stated<CustomType, String> olderStated = new IArgParser.Stated<>() {
            @Override
            public Class<CustomType> getTarget() {
                return CustomType.class;
            }

            @Override
            public Class<String> getStateType() {
                return String.class;
            }

            @Override
            public CustomType parseArg(ICommandArgument arg, String state) {
                return new CustomType("old-stated:" + state + ":" + arg.getValue());
            }
        };
        IArgParser.Stated<CustomType, String> newerStated = new IArgParser.Stated<>() {
            @Override
            public Class<CustomType> getTarget() {
                return CustomType.class;
            }

            @Override
            public Class<String> getStateType() {
                return String.class;
            }

            @Override
            public CustomType parseArg(ICommandArgument arg, String state) {
                return new CustomType("new-stated:" + state + ":" + arg.getValue());
            }
        };

        ArgParserManager manager = ArgParserManager.INSTANCE;
        manager.registry.register(olderStateless);
        manager.registry.register(newerStateless);
        manager.registry.register(olderStated);
        manager.registry.register(newerStated);
        try {
            ICommandArgument arg = CommandArguments.from("val").get(0);
            assertEquals("new:val", manager.parseStateless(CustomType.class, arg).label);
            assertEquals("new-stated:ctx:val", manager.parseStated(CustomType.class, String.class, arg, "ctx").label);
        } finally {
            manager.registry.unregister(newerStateless);
            manager.registry.unregister(olderStateless);
            manager.registry.unregister(newerStated);
            manager.registry.unregister(olderStated);
        }
    }
}
