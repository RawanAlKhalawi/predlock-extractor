package com.predlock.extractor.util;

import com.github.javaparser.ParseProblemException;
import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.type.Type;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

public final class ParseUtils {

    private static final Logger log = LoggerFactory.getLogger(ParseUtils.class);

    private static final Set<String> SKIP_DIRS = Set.of(
        "target", "build", "out",
        "generated-sources", "generated-test-sources", "apt-generated",
        "test", "test-classes", "it",
        "node_modules", ".git",
        "resources", "webapp", "static", "public",
        "META-INF", "WEB-INF"
    );

    private ParseUtils() {}

    public static boolean shouldSkip(File dir) {
        return SKIP_DIRS.contains(dir.getName());
    }

    public static String methodKey(MethodDeclaration method) {
        String className = method.findAncestor(ClassOrInterfaceDeclaration.class)
            .map(ClassOrInterfaceDeclaration::getNameAsString).orElse("");
        List<String> parameterTypes = new ArrayList<>();
        for (Parameter parameter : method.getParameters()) {
            String typeName = simpleErasedTypeName(parameter.getType());
            if (parameter.isVarArgs()) typeName += "[]";
            parameterTypes.add(typeName);
        }
        return className + "." + method.getNameAsString()
            + "(" + String.join(",", parameterTypes) + ")";
    }

    public static String simpleErasedTypeName(Type type) {
        String value = type.asString();
        StringBuilder erased = new StringBuilder();
        int genericDepth = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '<') {
                genericDepth++;
            } else if (c == '>') {
                genericDepth--;
            } else if (genericDepth == 0) {
                erased.append(c);
            }
        }

        String erasedName = erased.toString().trim();
        int suffixStart = erasedName.length();
        while (suffixStart > 0 && (erasedName.charAt(suffixStart - 1) == ']'
            || erasedName.charAt(suffixStart - 1) == '[')) {
            suffixStart--;
        }
        String suffix = erasedName.substring(suffixStart);
        String baseName = erasedName.substring(0, suffixStart);
        int lastDot = baseName.lastIndexOf('.');
        return (lastDot >= 0 ? baseName.substring(lastDot + 1) : baseName) + suffix;
    }

    public static List<CompilationUnit> parseFromDir(String dirPath) {
        List<CompilationUnit> results = new ArrayList<>();
        parseFromDir(dirPath, results);
        return results;
    }

    private static void parseFromDir(String dirPath, List<CompilationUnit> results) {
        File[] files = new File(dirPath).listFiles();
        if (files == null) return;
        for (File file : files) {
            if (file.isDirectory()) {
                if (!shouldSkip(file)) {
                    parseFromDir(file.getAbsolutePath(), results);
                }
            } else if (file.getName().toLowerCase().endsWith(".java")) {
                try {
                    results.add(StaticJavaParser.parse(file));
                } catch (ParseProblemException e) {
                    log.warn("Parse error in {}: {}", file.getPath(), e.getMessage());
                } catch (Exception e) {
                    log.warn("Error reading {}: {}", file.getPath(), e.getMessage());
                }
            }
        }
    }
}