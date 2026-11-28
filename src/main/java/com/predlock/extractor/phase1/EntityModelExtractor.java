package com.predlock.extractor.phase1;

import com.github.javaparser.ParseProblemException;
import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.MemberValuePair;
import com.github.javaparser.ast.expr.NormalAnnotationExpr;
import com.github.javaparser.ast.expr.SingleMemberAnnotationExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.ast.visitor.VoidVisitorAdapter;
import com.predlock.extractor.model.EntityModel;
import com.predlock.extractor.model.RelationshipInfo;
import com.predlock.extractor.util.ParseUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.util.*;

/**
 * Phase 1: Extracts the JPA entity model from Spring Boot source code.
 * <p>
 * Adapted from HBSniff's EntityParser annotation-reading logic.
 * Uses JavaParser {@link VoidVisitorAdapter} to walk all {@code .java} files
 * and extract {@code @Entity}, {@code @Table}, {@code @Column},
 * relationship annotations, and fetch types.
 */
public class EntityModelExtractor {

    private static final Logger log = LoggerFactory.getLogger(EntityModelExtractor.class);

    // Annotation constants (adapted from HBSniff Const.java)
    private static final String ENTITY_ANNOT = "Entity";
    private static final String TABLE_ANNOT = "Table";
    private static final Set<String> TABLE_ANNOT_QUALIFIED = Set.of(
        "Table",
        "javax.persistence.Table",
        "jakarta.persistence.Table"
    );
    private static final String COLUMN_ANNOT = "Column";
    private static final String JOIN_COLUMN_ANNOT = "JoinColumn";
    private static final String ONE_TO_MANY_ANNOT = "OneToMany";
    private static final String MANY_TO_ONE_ANNOT = "ManyToOne";
    private static final String MANY_TO_MANY_ANNOT = "ManyToMany";
    private static final String ONE_TO_ONE_ANNOT = "OneToOne";
    private static final String FETCH_ATTR = "fetch";
    private static final String NAME_ATTR = "name";
    private static final String EAGER = "EAGER";
    private static final String LAZY = "LAZY";

    private static final Set<String> RELATIONSHIP_ANNOTS = Set.of(
            ONE_TO_MANY_ANNOT, MANY_TO_ONE_ANNOT, MANY_TO_MANY_ANNOT, ONE_TO_ONE_ANNOT
    );

    /**
     * Scans the given project path for JPA entity classes and extracts
     * entity-to-table mappings, field-to-column mappings, and relationships.
     *
     * @param projectPath the root path of the Spring Boot project to analyze
     * @return the extracted {@link EntityModel}
     */
    public EntityModel extract(String projectPath) {
        EntityModel model = new EntityModel();
        List<CompilationUnit> cus = ParseUtils.parseFromDir(projectPath);

        // Pass 1: index every class declaration by simple name so we can resolve
        // superclasses and @MappedSuperclass parents within the project source.
        Map<String, ClassOrInterfaceDeclaration> classIndex = new HashMap<>();
        for (CompilationUnit cu : cus) {
            cu.findAll(ClassOrInterfaceDeclaration.class).forEach(c -> {
                classIndex.putIfAbsent(c.getNameAsString(), c);
            });
        }

        // Pass 2: visit @Entity classes, walking inheritance chains for each.
        for (CompilationUnit cu : cus) {
            cu.accept(new EntityVisitor(model, classIndex), null);
        }
        return model;
    }

    /**
     * VoidVisitorAdapter that visits class declarations and extracts JPA metadata.
     * Adapted from HBSniff's annotation-reading pattern using findAll(AnnotationExpr.class)
     * and MemberValuePair inspection.
     */
    private static class EntityVisitor extends VoidVisitorAdapter<Void> {
        private final EntityModel model;
        private final Map<String, ClassOrInterfaceDeclaration> classIndex;

        EntityVisitor(EntityModel model, Map<String, ClassOrInterfaceDeclaration> classIndex) {
            this.model = model;
            this.classIndex = classIndex;
        }

        @Override
        public void visit(ClassOrInterfaceDeclaration cls, Void arg) {
            super.visit(cls, arg);

            boolean isEntity = cls.getAnnotations().stream()
                .anyMatch(a -> a.getNameAsString().equals(ENTITY_ANNOT));
            if (!isEntity) return;

            String className = cls.getNameAsString();

            // @Table resolution unchanged — entity owns its table mapping
            String tableName = className.toLowerCase();
            for (AnnotationExpr annotation : cls.getAnnotations()) {
                if (!TABLE_ANNOT_QUALIFIED.contains(annotation.getNameAsString())) continue;
                String name = getAnnotationAttribute(annotation, NAME_ATTR);
                if (name != null && !name.isBlank()) { tableName = name; break; }
            }
            model.getEntityToTable().put(className, tableName);

            // Walk leaf → root, but skip duplicate field names (leaf shadows parent)
            Set<String> seenFields = new HashSet<>();
            for (ClassOrInterfaceDeclaration c : walkInheritanceChain(cls)) {
                for (FieldDeclaration field : c.getFields()) {
                    if (field.isStatic()) continue;
                    if (hasAnnotation(field, "Transient")) continue;

                    for (VariableDeclarator var : field.getVariables()) {
                        String fieldName = var.getNameAsString();
                        if (!seenFields.add(fieldName.toLowerCase(Locale.ROOT))) continue;

                        // Index every field under the LEAF entity's qualified name,
                        // regardless of which class actually declared it. PartTree and
                        // Phase 3 look up "Condition.activityStatus", not
                        // "SimpleAuditingEntity.activityStatus".
                        String qualifiedField = className + "." + fieldName;
                        processField(field, var, fieldName, qualifiedField);
                    }
                }
            }
        }

        /** Returns leaf class first, then each superclass / @MappedSuperclass parent
         *  resolvable within the project source. Library bases (e.g. Spring's
         *  Persistable<ID>) are silently skipped — they're not in classIndex. */
        private List<ClassOrInterfaceDeclaration> walkInheritanceChain(
            ClassOrInterfaceDeclaration leaf) {
            List<ClassOrInterfaceDeclaration> chain = new ArrayList<>();
            Set<String> visited = new HashSet<>();
            ClassOrInterfaceDeclaration current = leaf;
            while (current != null && visited.add(current.getNameAsString())) {
                chain.add(current);
                ClassOrInterfaceDeclaration next = null;
                for (ClassOrInterfaceType ext : current.getExtendedTypes()) {
                    ClassOrInterfaceDeclaration parent = classIndex.get(ext.getNameAsString());
                    if (parent == null) continue;
                    // Only walk into @Entity, @MappedSuperclass, or plain abstract bases
                    boolean isInheritable = parent.getAnnotations().stream()
                        .map(AnnotationExpr::getNameAsString)
                        .anyMatch(n -> n.equals("Entity") || n.equals("MappedSuperclass"))
                        || parent.isAbstract();
                    if (isInheritable) { next = parent; break; }
                }
                current = next;
            }
            return chain;
        }

        private boolean hasAnnotation(FieldDeclaration field, String name) {
            return field.getAnnotations().stream()
                .anyMatch(a -> a.getNameAsString().equals(name));
        }

        /** Extracted from the original visit() method body — relationship/column logic
         *  unchanged, just lifted into a helper so we can call it per-field. */
        private void processField(FieldDeclaration field, VariableDeclarator var,
                                  String fieldName, String qualifiedField) {
            String relAnnot = null;
            for (AnnotationExpr annotation : field.getAnnotations()) {
                if (RELATIONSHIP_ANNOTS.contains(annotation.getNameAsString())) {
                    relAnnot = annotation.getNameAsString();
                    break;
                }
            }

            if (relAnnot != null) {
                String relationType = toRelationType(relAnnot);
                String fetchType = getDefaultFetchType(relAnnot);
                for (AnnotationExpr annotation : field.getAnnotations()) {
                    if (annotation.getNameAsString().equals(relAnnot)) {
                        String fetchVal = getAnnotationAttribute(annotation, FETCH_ATTR);
                        if (fetchVal != null) {
                            if (fetchVal.contains(EAGER)) fetchType = EAGER;
                            else if (fetchVal.contains(LAZY)) fetchType = LAZY;
                        }
                        break;
                    }
                }
                String joinColumn = null;
                for (AnnotationExpr annotation : field.getAnnotations()) {
                    if (annotation.getNameAsString().equals(JOIN_COLUMN_ANNOT)) {
                        joinColumn = getAnnotationAttribute(annotation, NAME_ATTR);
                        break;
                    }
                }
                String targetEntity = extractTargetEntity(var.getType());
                model.getRelationships().put(qualifiedField,
                    new RelationshipInfo(targetEntity, joinColumn, fetchType, relationType));
            } else {
                String columnName = fieldName;
                for (AnnotationExpr annotation : field.getAnnotations()) {
                    if (annotation.getNameAsString().equals(COLUMN_ANNOT)) {
                        String name = getAnnotationAttribute(annotation, NAME_ATTR);
                        if (name != null) columnName = name;
                        break;
                    }
                }
                model.getFieldToColumn().put(qualifiedField, columnName);
            }
        }
    }

    /**
     * Extract a named attribute value from an annotation.
     * Adapted from HBSniff's MemberValuePair reading pattern.
     */
    private static String getAnnotationAttribute(AnnotationExpr annotation, String attrName) {
        if (annotation instanceof NormalAnnotationExpr normal) {
            for (MemberValuePair mvp : normal.getPairs()) {
                if (mvp.getNameAsString().equals(attrName)) {
                    String val = mvp.getValue().toString();
                    // Strip quotes if present
                    if (val.startsWith("\"") && val.endsWith("\"")) {
                        val = val.substring(1, val.length() - 1);
                    }
                    return val;
                }
            }
        } else if (annotation instanceof SingleMemberAnnotationExpr single) {
            // Single-member annotation: @Table("orders") maps to "value" attr
            if (attrName.equals("value") || attrName.equals(NAME_ATTR)) {
                String val = single.getMemberValue().toString();
                if (val.startsWith("\"") && val.endsWith("\"")) {
                    val = val.substring(1, val.length() - 1);
                }
                return val;
            }
        }
        return null;
    }

    /**
     * Convert annotation name to relation type constant.
     */
    private static String toRelationType(String annotName) {
        return switch (annotName) {
            case ONE_TO_MANY_ANNOT -> "ONE_TO_MANY";
            case MANY_TO_ONE_ANNOT -> "MANY_TO_ONE";
            case MANY_TO_MANY_ANNOT -> "MANY_TO_MANY";
            case ONE_TO_ONE_ANNOT -> "ONE_TO_ONE";
            default -> annotName;
        };
    }

    /**
     * Return the JPA default fetch type for a relationship annotation.
     * @XxxToOne defaults to EAGER; @XxxToMany defaults to LAZY.
     */
    private static String getDefaultFetchType(String annotName) {
        return switch (annotName) {
            case ONE_TO_MANY_ANNOT, MANY_TO_MANY_ANNOT -> LAZY;
            case MANY_TO_ONE_ANNOT, ONE_TO_ONE_ANNOT -> EAGER;
            default -> LAZY;
        };
    }

    /**
     * Extract the target entity name from a field type.
     * Handles generic collections like {@code List<OrderItem>} by extracting the type argument.
     * Adapted from HBSniff Utils.extractTypeFromCollection.
     */
    private static String extractTargetEntity(Type type) {
        if (type instanceof ClassOrInterfaceType cit) {
            Optional<com.github.javaparser.ast.NodeList<Type>> typeArgs = cit.getTypeArguments();
            if (typeArgs.isPresent() && !typeArgs.get().isEmpty()) {
                // e.g. List<OrderItem> → "OrderItem"
                Type inner = typeArgs.get().get(0);
                if (inner instanceof ClassOrInterfaceType innerCit) {
                    return innerCit.getNameAsString();
                }
                return inner.asString();
            }
            return cit.getNameAsString();
        }
        return type.asString();
    }
}
