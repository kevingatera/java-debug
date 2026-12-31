/*******************************************************************************
* Copyright (c) 2026 Kevin Gatera and others.
* All rights reserved. This program and the accompanying materials
* are made available under the terms of the Eclipse Public License v1.0
* which accompanies this distribution, and is available at
* http://www.eclipse.org/legal/epl-v10.html
*
* Contributors:
*     Kevin Gatera - line numbers from the program's compiled classes
*******************************************************************************/

package com.microsoft.java.debug.standalone;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Which lines of which source files have code, read from the class files in the
 * debuggee's class path folders. A source file is known by its package path and
 * name, as in "shapes/Circle.java".
 */
final class LineIndex {
    /** The classes compiled from each source file, with the lines each has code on. */
    private final Map<String, Map<String, BitSet>> files = new HashMap<>();

    LineIndex(List<Path> folders) {
        for (Path folder : folders) {
            if (!Files.isDirectory(folder)) {
                continue;
            }
            try (Stream<Path> paths = Files.walk(folder)) {
                paths.filter(path -> path.toString().endsWith(".class")).forEach(this::read);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    boolean hasFile(String sourcePath) {
        return files.containsKey(sourcePath);
    }

    /**
     * The top-level class to watch for a line, or null when no class compiled
     * from the file has code there. The core also watches its nested classes.
     */
    String classAt(String sourcePath, int line) {
        Map<String, BitSet> classes = files.getOrDefault(sourcePath, Map.of());
        List<String> holding = new ArrayList<>();
        classes.forEach((name, lines) -> {
            if (line > 0 && lines.get(line)) {
                holding.add(name);
            }
        });
        return holding.stream().sorted().findFirst().map(name -> classes.keySet().stream()
                .filter(outer -> name.equals(outer) || name.startsWith(outer + "$"))
                .min((a, b) -> a.length() - b.length())
                .orElse(name)).orElse(null);
    }

    private void read(Path classFile) {
        try (InputStream bytes = Files.newInputStream(classFile)) {
            ClassReader reader = new ClassReader(bytes);
            String internalName = reader.getClassName();
            String folder = internalName.substring(0, internalName.lastIndexOf('/') + 1);
            BitSet lines = new BitSet();
            String[] source = new String[1];
            reader.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visitSource(String file, String debug) {
                    source[0] = file;
                }

                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                        String[] exceptions) {
                    // A bridge method has its class's line and none of the learner's code.
                    if ((access & Opcodes.ACC_BRIDGE) != 0) {
                        return null;
                    }
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitLineNumber(int line, Label start) {
                            lines.set(line);
                        }
                    };
                }
            }, ClassReader.SKIP_FRAMES);
            if (source[0] != null) {
                files.computeIfAbsent(folder + source[0], key -> new HashMap<>())
                        .put(internalName.replace('/', '.'), lines);
            }
        } catch (IOException | IllegalArgumentException e) {
            // A file that is not a readable class claims no lines.
            Main.LOGGER.warning("Skipped " + classFile + ": " + e);
        }
    }
}
