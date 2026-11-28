package com.predlock.extractor.phase4;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.predlock.extractor.model.EntityModel;
import com.predlock.extractor.model.ResolvedTransaction;
import com.predlock.extractor.model.SqlOperation;
import com.predlock.extractor.model.TransactionTemplate;
import com.predlock.extractor.phase2.TransactionBoundaryExtractor;
import com.predlock.extractor.phase3.SqlQueryCollector;
import com.predlock.extractor.phase5.DeadlockAnalyzerInputGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

class OverloadedMethodResolutionTest {

    @Test
    void unqualifiedLocalCallDoesNotBreakPhaseFour(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("LocalCallService.java"), """
            import org.springframework.stereotype.Service;
            import org.springframework.transaction.annotation.Transactional;

            @Service
            public class LocalCallService {
                @Transactional
                public void process(String x) { save(x); }

                private void save(String value) {}
            }
            """);

        List<TransactionTemplate> templates =
            new TransactionBoundaryExtractor().extract(tempDir.toString());
        List<ResolvedTransaction> transactions = assertDoesNotThrow(() ->
            new CallGraphPropagator().propagate(
                templates, Map.of(), new EntityModel(), tempDir.toString()));

        assertEquals(1, transactions.size());
        assertEquals("LocalCallService.process(String)", transactions.get(0).getTransactionId());
    }

    @Test
    void overloadedServiceAndDaoMethodsResolveToTheirOwnTables(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("OrderPaymentServiceImpl.java"), """
            import org.springframework.stereotype.Service;
            import org.springframework.transaction.annotation.Transactional;

            @Service
            public class OrderPaymentServiceImpl {
                private OrderPaymentDao dao;

                @Transactional
                public void save(OrderPayment a) { dao.save(a); }

                @Transactional
                public void save(PaymentTransaction b) { dao.save(b); }
            }
            """);
        Files.writeString(tempDir.resolve("OrderPaymentDao.java"), """
            import org.springframework.data.jpa.repository.Query;
            import org.springframework.stereotype.Repository;

            @Repository
            public interface OrderPaymentDao {
                @Query(value = "INSERT INTO A(id) VALUES (1)", nativeQuery = true)
                void save(OrderPayment a);

                @Query(value = "INSERT INTO B(id) VALUES (1)", nativeQuery = true)
                void save(PaymentTransaction b);
            }
            """);
        Files.writeString(tempDir.resolve("OrderPayment.java"), "public class OrderPayment {}");
        Files.writeString(tempDir.resolve("PaymentTransaction.java"), "public class PaymentTransaction {}");

        EntityModel entityModel = new EntityModel();
        List<TransactionTemplate> templates =
            new TransactionBoundaryExtractor().extract(tempDir.toString());
        Map<String, List<SqlOperation>> sqlMap =
            new SqlQueryCollector().collect(tempDir.toString(), entityModel);
        List<ResolvedTransaction> transactions = new CallGraphPropagator().propagate(
            templates, sqlMap, entityModel, tempDir.toString());

        assertEquals(List.of(
            "OrderPaymentServiceImpl.save(OrderPayment)",
            "OrderPaymentServiceImpl.save(PaymentTransaction)"
        ), transactions.stream().map(ResolvedTransaction::getTransactionId).toList());

        Map<String, String> transactionTables = transactions.stream().collect(Collectors.toMap(
            ResolvedTransaction::getTransactionId,
            transaction -> transaction.getOrderedStatements().stream()
                .flatMap(operation -> operation.getTables().stream())
                .distinct()
                .collect(Collectors.joining(","))));
        assertEquals("A", transactionTables.get("OrderPaymentServiceImpl.save(OrderPayment)"));
        assertEquals("B", transactionTables.get("OrderPaymentServiceImpl.save(PaymentTransaction)"));

        Path output = tempDir.resolve("analyzer-input.json");
        JsonNode generated = new ObjectMapper().readTree(
            new DeadlockAnalyzerInputGenerator().generate(transactions, 1, output.toString()));
        assertEquals("T1_OrderPaymentServiceImpl_save_OrderPayment",
            generated.get("transactions").get(0).get("id").asText());
        assertEquals("T1_OrderPaymentServiceImpl_save_PaymentTransaction",
            generated.get("transactions").get(1).get("id").asText());
    }
}
