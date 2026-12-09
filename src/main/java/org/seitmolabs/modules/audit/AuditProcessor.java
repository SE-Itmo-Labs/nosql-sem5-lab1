package org.seitmolabs.modules.audit;

import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.List;

import com.datastax.oss.driver.api.core.CqlSession;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.cassandra.core.CassandraAdminTemplate;
import org.springframework.data.cassandra.core.convert.MappingCassandraConverter;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Slf4j
@Component
public class AuditProcessor {
    private final List<AuditDelivery<?>> deliveries;
    private final String contactPoints;
    private final String datacenter;
    private final String keyspace;
    private CqlSession session;
    private CassandraAdminTemplate cassandra;

    public AuditProcessor(List<AuditDelivery<?>> deliveries,
            @Value("${spring.cassandra.contact-points:localhost:9042}") String contactPoints,
            @Value("${spring.cassandra.local-datacenter:datacenter1}") String datacenter,
            @Value("${spring.cassandra.keyspace-name:lab3}") String keyspace) {

        this.deliveries = deliveries;
        this.contactPoints = contactPoints;
        this.datacenter = datacenter;

        if (!keyspace.matches("[a-z][a-z0-9_]*")) {
            throw new IllegalArgumentException("Invalid Cassandra keyspace");
        }

        this.keyspace = keyspace;
    }

    @Scheduled(fixedDelayString = "${app.notification.audit-delay:2s}")
    public void deliverPending() {
        for (AuditDelivery<?> delivery : deliveries) {
            deliverPending(delivery);
        }
    }

    private <T> void deliverPending(AuditDelivery<T> delivery) {
        for (T event : delivery.findPending()) {
            try {
                delivery.deliver(event, template());
                delivery.markDelivered(event);
            } catch (RuntimeException exception) {
                log.warn("Failed to deliver audit event from {}: {}", delivery.getClass().getSimpleName(), exception.toString());
                closeSession();
                break;
            }
        }
    }

    private CassandraAdminTemplate template() {
        if (cassandra != null) {
            return cassandra;
        }

        var builder = CqlSession.builder().withLocalDatacenter(datacenter);

        Arrays.stream(contactPoints.split(",")).map(String::trim).forEach(point -> {
            String[] parts = point.split(":", 2);
            builder.addContactPoint(new InetSocketAddress(parts[0],
                    parts.length == 2 ? Integer.parseInt(parts[1]) : 9042));
        });
        CqlSession created = builder.withKeyspace(keyspace).build();
        try {
            var converter = new MappingCassandraConverter();
            converter.afterPropertiesSet();
            var template = new CassandraAdminTemplate(created, converter);
            for (AuditDelivery<?> delivery : deliveries) {
                delivery.prepare(template, converter);
            }
            session = created;
            cassandra = template;
            return template;
        } catch (RuntimeException exception) {
            created.close();
            throw exception;
        }
    }

    @PreDestroy
    public void closeSession() {
        if (session != null) {
            session.close();
            session = null;
            cassandra = null;
        }
    }
}
