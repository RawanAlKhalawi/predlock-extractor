package com.predlock.extractor.phase2;

import com.github.javaparser.ParseProblemException;
import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.MemberValuePair;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NormalAnnotationExpr;
import com.github.javaparser.ast.visitor.VoidVisitorAdapter;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.predlock.extractor.model.TransactionTemplate;
import com.predlock.extractor.util.ParseUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Phase 2: Detects transactional method boundaries in Spring Boot source code.
 * <p>
 * Adapted from SpringSentinel's @Transactional detection logic
 * (AnalysisRules.checkBlockingTransactional / checkTransactionTimeout).
 * Uses JavaParser {@link VoidVisitorAdapter} to walk all {@code @Service} and
 * {@code @Component} classes and extract transactional method metadata.
 */
public class TransactionBoundaryExtractor {

    private static final Logger log = LoggerFactory.getLogger(TransactionBoundaryExtractor.class);

    private static final String TRANSACTIONAL_ANNOT = "Transactional";
    private static final String SERVICE_ANNOT = "Service";
    private static final String COMPONENT_ANNOT = "Component";

    private static final Set<String> SPRING_BEAN_ANNOTS = Set.of(
            SERVICE_ANNOT, COMPONENT_ANNOT, "Repository", "Controller", "RestController"
    );

    private static final Set<String> REPO_SUPERINTERFACES = Set.of(
        "JpaRepository", "CrudRepository", "PagingAndSortingRepository",
        "Repository", "JpaSpecificationExecutor", "ReactiveCrudRepository"
    );

    /**
     * Scans the given project path for transactional methods and extracts
     * their boundaries, including propagation, isolation, readOnly,
     * self-invocation detection, and the list of methods called within each transaction.
     *
     * @param projectPath the root path of the Spring Boot project to analyze
     * @return a list of {@link TransactionTemplate} representing each transactional method
     */
    public List<TransactionTemplate> extract(String projectPath) {
        List<TransactionTemplate> results = new ArrayList<>();

        List<CompilationUnit> cus = ParseUtils.parseFromDir(projectPath);

        for (CompilationUnit cu : cus) {
            cu.accept(new TransactionalVisitor(results), null);
        }

        return results;
    }

    /**
     * Visitor that processes class declarations to find @Transactional methods.
     * Adapted from SpringSentinel's pattern of using
     * {@code m.isAnnotationPresent("Transactional")} and
     * {@code m.getAnnotationByName("Transactional")} to detect and read attributes.
     */
    private static class TransactionalVisitor extends VoidVisitorAdapter<Void> {

        private final List<TransactionTemplate> results;

        TransactionalVisitor(List<TransactionTemplate> results) {
            this.results = results;
        }

        @Override
        public void visit(ClassOrInterfaceDeclaration cls, Void arg) {
            super.visit(cls, arg);

            // Check if class is a Spring bean (@Service, @Component, etc.)
            boolean isSpringBean = cls.getAnnotations().stream()
                .anyMatch(a -> SPRING_BEAN_ANNOTS.contains(a.getNameAsString()));

            // Also accept concrete classes that have at least one method-level
            // @Transactional without a stereotype annotation — covers services
            // like MerasService that use @Transactional only at method level.
            // Interfaces are excluded: they are contracts, not execution roots.
            if (!isSpringBean && !cls.isInterface()) {
                isSpringBean = cls.getMethods().stream()
                    .anyMatch(m -> m.isAnnotationPresent(TRANSACTIONAL_ANNOT));
            }

            if (!isSpringBean) {
                return;
            }

            // Skip repository interfaces. Spring Data repos are not transaction roots:
            // their @Transactional annotations either (a) join an outer service tx via
            // REQUIRED propagation, in which case their SQL is composed via the
            // call graph, or (b) describe propagation hints (NOT_SUPPORTED, readOnly)
            // that are only meaningful when called from a service. Treating each
            // repo method as its own transaction pollutes the template list with
            // single-statement single-method "transactions" that swamp the real
            // service-level transactions and prevent deadlock cycles from being
            // constructed across multiple repo calls.
            if (isRepositoryInterface(cls)) {
                log.debug("Skipping repository interface {} as transaction root", cls.getNameAsString());
                return;
            }

            String className = cls.getNameAsString();

            // Check for class-level @Transactional (applies to all public methods)
            boolean classLevelTransactional = cls.isAnnotationPresent(TRANSACTIONAL_ANNOT);
            AnnotationExpr classTransactionalAnnot = classLevelTransactional
                    ? cls.getAnnotationByName(TRANSACTIONAL_ANNOT).orElse(null)
                    : null;

            // Collect names of all @Transactional methods in this class for self-invocation detection
            // Adapted from SpringSentinel: filter methods by isAnnotationPresent("Transactional")
            Set<String> transactionalMethodNames = cls.getMethods().stream()
                    .filter(m -> m.isAnnotationPresent(TRANSACTIONAL_ANNOT) || classLevelTransactional)
                    .map(MethodDeclaration::getNameAsString)
                    .collect(Collectors.toSet());

            // Process each method
            for (MethodDeclaration method : cls.getMethods()) {
                boolean methodLevelTransactional = method.isAnnotationPresent(TRANSACTIONAL_ANNOT);

                if (!methodLevelTransactional && !classLevelTransactional) {
                    continue;
                }

                // Use method-level annotation if present, else class-level
                // Adapted from SpringSentinel: m.getAnnotationByName("Transactional")
                AnnotationExpr effectiveAnnot = methodLevelTransactional
                        ? method.getAnnotationByName(TRANSACTIONAL_ANNOT).orElse(null)
                        : classTransactionalAnnot;

                String propagation = "REQUIRED";
                String isolation = "DEFAULT";
                boolean readOnly = false;

                if (effectiveAnnot != null) {
                    propagation = readAnnotationAttr(effectiveAnnot, "propagation", "REQUIRED");
                    isolation = readAnnotationAttr(effectiveAnnot, "isolation", "DEFAULT");
                    String readOnlyVal = readAnnotationAttr(effectiveAnnot, "readOnly", null);
                    if ("true".equals(readOnlyVal)) {
                        readOnly = true;
                    }
                }

                // Strip enum prefix (e.g. "Propagation.REQUIRED" → "REQUIRED")
                if (propagation.contains(".")) {
                    propagation = propagation.substring(propagation.lastIndexOf('.') + 1);
                }
                if (isolation.contains(".")) {
                    isolation = isolation.substring(isolation.lastIndexOf('.') + 1);
                }

                // NOT_SUPPORTED and NEVER do not establish a transaction at runtime.
                // SUPPORTS only joins an outer tx if one exists — for static analysis we
                // conservatively skip it too (treating it as non-transactional from the
                // service-method entry point), since the alternative is phantom transactions.
                if ("NOT_SUPPORTED".equals(propagation)
                    || "NEVER".equals(propagation)
                    || "SUPPORTS".equals(propagation)) {
                    log.debug("Skipping non-tx propagation {} on {}.{}",
                        propagation, className, method.getNameAsString());
                    continue;
                }

                // Collect all method calls inside this method body
                // Adapted from SpringSentinel: m.findAll(MethodCallExpr.class)
                List<String> calledMethods = new ArrayList<>();
                boolean selfInvocation = false;

                for (MethodCallExpr call : method.findAll(MethodCallExpr.class)) {
                    String callName;
                    if (call.getScope().isPresent()) {
                        callName = call.getScope().get().toString() + "." + call.getNameAsString();
                    } else {
                        callName = call.getNameAsString();
                    }
                    calledMethods.add(callName);

                    // Self-invocation: calling another @Transactional method in the same class
                    // without scope (direct call) or via "this"
                    String calledName = call.getNameAsString();
                    if (transactionalMethodNames.contains(calledName)
                            && !calledName.equals(method.getNameAsString())) {
                        boolean isSameClass = call.getScope().isEmpty()
                                || call.getScope().get().toString().equals("this");
                        if (isSameClass) {
                            selfInvocation = true;
                        }
                    }
                }

                TransactionTemplate template = new TransactionTemplate();
                template.setMethodSignature(ParseUtils.methodKey(method));
                template.setClassName(className);
                template.setMethodName(method.getNameAsString());
                template.setPropagation(propagation);
                template.setIsolation(isolation);
                template.setReadOnly(readOnly);
                template.setSelfInvocation(selfInvocation);
                template.setCalledMethods(calledMethods);

                results.add(template);
            }
        }

        private boolean isRepositoryInterface(ClassOrInterfaceDeclaration cls) {
            // Annotation-based: @Repository or @RepositoryRestResource on a class/interface
            // that does not also carry @Service/@Component (which would make it a service-level bean).
            boolean hasRepoAnnot = cls.getAnnotations().stream()
                .map(AnnotationExpr::getNameAsString)
                .anyMatch(n -> n.equals("Repository") || n.equals("RepositoryRestResource"));
            boolean hasServiceAnnot = cls.getAnnotations().stream()
                .map(AnnotationExpr::getNameAsString)
                .anyMatch(n -> n.equals("Service") || n.equals("Component"));
            if (hasRepoAnnot && !hasServiceAnnot) return true;

            // Structural: extends/implements a Spring Data base interface
            for (ClassOrInterfaceType ext : cls.getExtendedTypes()) {
                if (REPO_SUPERINTERFACES.contains(ext.getNameAsString())) return true;
            }
            for (ClassOrInterfaceType impl : cls.getImplementedTypes()) {
                if (REPO_SUPERINTERFACES.contains(impl.getNameAsString())) return true;
            }
            return false;
        }
    }

    /**
     * Read a named attribute from an annotation expression.
     * Returns the default value if the attribute is not found.
     */
    private static String readAnnotationAttr(AnnotationExpr annotation, String attrName, String defaultValue) {
        if (annotation instanceof NormalAnnotationExpr normal) {
            for (MemberValuePair mvp : normal.getPairs()) {
                if (mvp.getNameAsString().equals(attrName)) {
                    String val = mvp.getValue().toString();
                    // Strip quotes
                    if (val.startsWith("\"") && val.endsWith("\"")) {
                        val = val.substring(1, val.length() - 1);
                    }
                    return val;
                }
            }
        }
        return defaultValue;
    }
}
