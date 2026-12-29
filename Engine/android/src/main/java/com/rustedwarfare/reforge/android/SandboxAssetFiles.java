package com.rustedwarfare.reforge.android;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Installs the fixed internal fixtures without replacing unknown local data. */
public final class SandboxAssetFiles {
    private SandboxAssetFiles() { }

    public static Set<String> paths() {
        Set<String> names = new HashSet<>();
        for (String phase : new String[] {"P001-移动沙盒输入", "P002-知识沙盒输入"})
            for (String name : new String[] {"maps/p001-controlled.tmx", "tilesets/p001-ground.tsx",
                    "tilesets/p001-rock.tsx", "units/weaponless_tank.ini", "assets/ground.png",
                    "assets/rock.png", "assets/unit.png"})
                names.add("sandbox-inputs/" + phase + "/" + name);
        names.add("sandbox-inputs/P002-知识沙盒输入/sandbox.properties");
        return Collections.unmodifiableSet(names);
    }

    public static void install(Path destination, Map<String, byte[]> payload) throws IOException {
        install(destination, payload, (name, data) -> false);
    }

    static void install(Path destination, Map<String, byte[]> payload,
                        java.util.function.BiPredicate<String, byte[]> previous) throws IOException {
        Set<Path> updates = new HashSet<>();
        if (!payload.keySet().equals(paths()))
            throw new IllegalArgumentException("Expected the exact owned sandbox assets");
        if (!destination.isAbsolute() || !destination.normalize().equals(destination))
            throw new IllegalArgumentException("Expected an absolute normalized destination");
        Map<Path, byte[]> files = new LinkedHashMap<>();
        Set<Path> directories = new HashSet<>();
        directories.add(destination);
        for (String name : paths()) {
            byte[] bytes = payload.get(name);
            if (bytes == null) throw new IllegalArgumentException("Missing asset bytes: " + name);
            Path target = destination.resolve(name);
            files.put(target, bytes.clone());
            for (Path parent = target.getParent(); parent.startsWith(destination); parent = parent.getParent())
                directories.add(parent);
        }
        checkPath(destination);
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
            Files.walkFileTree(destination, new SimpleFileVisitor<Path>() {
                @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) throws IOException {
                    checkPath(directory);
                    if (!directories.contains(directory)) throw new IOException("Unknown sandbox directory: " + directory);
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                    checkPath(file);
                    byte[] expected = files.get(file);
                    if (!attributes.isRegularFile() || expected == null)
                        throw new IOException("Unknown sandbox file: " + file);
                    byte[] current = Files.readAllBytes(file);
                    if (!Arrays.equals(current, expected)) {
                        String name = destination.relativize(file).toString().replace(java.io.File.separatorChar, '/');
                        if (!previous.test(name, current)) throw new IOException("Changed sandbox file: " + file);
                        updates.add(file);
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        }
        // Complete validation precedes the first write; partial IO failures remain for diagnosis.
        for (Map.Entry<Path, byte[]> entry : files.entrySet()) {
            Path target = entry.getKey();
            checkPath(target);
            if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
            if (!updates.contains(target) && Files.exists(target, LinkOption.NOFOLLOW_LINKS)) continue;
            Files.createDirectories(target.getParent());
            checkPath(target);
            Path temp = Files.createTempFile(destination.getParent(), ".sandbox-", ".tmp");
            try {
                Files.write(temp, entry.getValue(), StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                Files.move(temp, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temp);
            }
        }
    }

    private static void checkPath(Path path) throws IOException {
        for (Path component = path; component != null; component = component.getParent()) {
            if (!Files.exists(component, LinkOption.NOFOLLOW_LINKS)) continue;
            BasicFileAttributes attributes = Files.readAttributes(component, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attributes.isSymbolicLink() || attributes.isOther() || !component.toRealPath().equals(component))
                throw new IOException("Linked or noncanonical sandbox path: " + component);
        }
    }
}
