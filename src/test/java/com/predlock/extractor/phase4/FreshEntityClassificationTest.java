package com.predlock.extractor.phase4;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import com.predlock.extractor.model.EntityModel;
import com.predlock.extractor.model.ResolvedTransaction;
import com.predlock.extractor.model.SqlOperation;
import com.predlock.extractor.model.TransactionTemplate;
import com.predlock.extractor.phase2.TransactionBoundaryExtractor;
import com.predlock.extractor.phase3.SqlQueryCollector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FreshEntityClassificationTest {

    @Test
    void helperNamedPersistPropagatesSaveAsSelectThenUpdate(@TempDir Path tempDir) throws Exception {
        write(tempDir, "OrderService.java", """
            import org.springframework.stereotype.Service;
            import org.springframework.transaction.annotation.Transactional;

            @Service
            public class OrderService {
                private OrderDao dao;

                @Transactional
                public void process(Order order) {
                    persist(order);
                    this.persist(order);
                }

                public Order persist(Order order) { return dao.save(order); }
            }
            """);
        write(tempDir, "OrderDao.java", """
            import org.springframework.stereotype.Repository;

            @Repository
            public interface OrderDao {
                Order save(Order order);
            }
            """);

        List<SqlOperation> operations = resolve(tempDir, "Order", "orders", "Order.a");

        assertEquals(List.of("SELECT", "UPDATE"),
            operations.stream().map(SqlOperation::getType).toList());
    }

    @Test
    void factoryCreatedEntitySettersAndSaveProduceOneInsert(@TempDir Path tempDir) throws Exception {
        write(tempDir, "OrderService.java", """
            import org.springframework.stereotype.Service;
            import org.springframework.transaction.annotation.Transactional;

            @Service
            public class OrderService {
                private OrderDao dao;

                @Transactional
                public void process() {
                    Order order = dao.create();
                    order.setA(1);
                    dao.save(order);
                }
            }
            """);
        write(tempDir, "OrderDao.java", """
            import org.springframework.stereotype.Repository;

            @Repository
            public interface OrderDao {
                Order create();
                Order save(Order order);
            }
            """);

        List<SqlOperation> operations = resolve(tempDir, "Order", "orders", "Order.a");

        assertEquals(List.of("INSERT"),
            operations.stream().map(SqlOperation::getType).toList());
        assertEquals(List.of("orders"), operations.get(0).getTables());
    }

    @Test
    void newImplementationSavedThroughMergeWrapperProducesOneInsert(@TempDir Path tempDir)
        throws Exception {
        write(tempDir, "TokenService.java", """
            import org.springframework.stereotype.Service;
            import org.springframework.transaction.annotation.Transactional;

            @Service
            public class TokenService {
                private TokenDao tokenDao;

                @Transactional
                public void process() {
                    TokenImpl token = new TokenImpl();
                    tokenDao.saveToken(token);
                }
            }
            """);
        write(tempDir, "TokenDao.java", """
            import jakarta.persistence.EntityManager;
            import org.springframework.stereotype.Repository;

            @Repository
            public class TokenDao {
                private EntityManager entityManager;

                public TokenImpl saveToken(TokenImpl token) {
                    return entityManager.merge(token);
                }
            }
            """);

        List<SqlOperation> operations = resolve(tempDir, "Token", "tokens", "Token.name");

        assertEquals(List.of("INSERT"),
            operations.stream().map(SqlOperation::getType).toList());
        assertEquals(List.of("tokens"), operations.get(0).getTables());
    }

    @Test
    void directMergeOfNewEntityProducesOneInsert(@TempDir Path tempDir) throws Exception {
        write(tempDir, "TokenService.java", """
            import jakarta.persistence.EntityManager;
            import org.springframework.stereotype.Service;
            import org.springframework.transaction.annotation.Transactional;

            @Service
            public class TokenService {
                private EntityManager entityManager;

                @Transactional
                public void process() {
                    TokenImpl token = new TokenImpl();
                    entityManager.merge(token);
                }
            }
            """);

        List<SqlOperation> operations = resolve(tempDir, "Token", "tokens", "Token.name");

        assertEquals(List.of("INSERT"),
            operations.stream().map(SqlOperation::getType).toList());
        assertEquals(List.of("tokens"), operations.get(0).getTables());
    }

    @Test
    void getSessionPersistProducesInsert(@TempDir Path tempDir) throws Exception {
        write(tempDir, "OrderService.java", """
            import org.hibernate.Session;
            import org.springframework.stereotype.Service;
            import org.springframework.transaction.annotation.Transactional;

            @Service
            public class OrderService {
                private Session getSession() { return null; }

                @Transactional
                public void process(Order order) {
                    getSession().persist(order);
                }
            }
            """);

        List<SqlOperation> operations = resolve(tempDir, "Order", "orders", "Order.a");

        assertEquals(List.of("INSERT"),
            operations.stream().map(SqlOperation::getType).toList());
        assertEquals(List.of("orders"), operations.get(0).getTables());
    }

    @Test
    void superSavePropagatesParentOperationsWithoutSuperTable(@TempDir Path tempDir)
        throws Exception {
        write(tempDir, "BaseService.java", """
            public class BaseService {
                private OrderDao dao;

                public void save(Order order) {
                    dao.findAll();
                }
            }
            """);
        write(tempDir, "OrderDao.java", """
            import java.util.List;
            import org.springframework.data.jpa.repository.Query;
            import org.springframework.stereotype.Repository;

            @Repository
            public interface OrderDao {
                @Query(value = "SELECT * FROM orders", nativeQuery = true)
                List<Order> findAll();
            }
            """);
        write(tempDir, "OrderService.java", """
            import org.springframework.stereotype.Service;
            import org.springframework.transaction.annotation.Transactional;

            @Service
            public class OrderService extends BaseService {
                @Transactional
                public void process(Order order) {
                    super.save(order);
                }
            }
            """);

        List<SqlOperation> operations = resolve(tempDir, "Order", "orders", "Order.a");

        assertEquals(List.of("SELECT"),
            operations.stream().map(SqlOperation::getType).toList());
        assertEquals(List.of("orders"), operations.get(0).getTables());
        assertFalse(operations.stream().flatMap(operation -> operation.getTables().stream())
            .anyMatch("super"::equals));
    }

    private List<SqlOperation> resolve(Path tempDir, String entityName, String tableName,
                                       String field) {
        EntityModel entityModel = new EntityModel();
        entityModel.getEntityToTable().put(entityName, tableName);
        entityModel.getEntityToTable().put(entityName + "Impl", tableName);
        entityModel.getFieldToColumn().put(field, field.substring(field.indexOf('.') + 1));

        List<TransactionTemplate> templates =
            new TransactionBoundaryExtractor().extract(tempDir.toString());
        Map<String, List<SqlOperation>> sqlMap =
            new SqlQueryCollector().collect(tempDir.toString(), entityModel);
        List<ResolvedTransaction> transactions = new CallGraphPropagator().propagate(
            templates, sqlMap, entityModel, tempDir.toString());
        assertEquals(1, transactions.size());
        return transactions.get(0).getOrderedStatements();
    }

    private void write(Path directory, String fileName, String content) throws Exception {
        Files.writeString(directory.resolve(fileName), content);
    }
}
