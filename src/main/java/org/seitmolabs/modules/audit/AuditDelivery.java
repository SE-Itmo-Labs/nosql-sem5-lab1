package org.seitmolabs.modules.audit;

import java.util.List;

import org.springframework.data.cassandra.core.CassandraAdminTemplate;
import org.springframework.data.cassandra.core.convert.CassandraConverter;

/** Supplies one type of audit event and its Cassandra projection. */
public interface AuditDelivery<T> {
    List<T> findPending();

    void prepare(CassandraAdminTemplate cassandra, CassandraConverter converter);

    void deliver(T event, CassandraAdminTemplate cassandra);

    void markDelivered(T event);
}
