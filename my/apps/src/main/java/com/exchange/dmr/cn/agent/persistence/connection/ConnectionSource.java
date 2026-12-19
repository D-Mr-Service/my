package com.exchange.dmr.cn.agent.persistence.connection;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * Trusted JDBC connection supplier, supplied by the host DataSource.
 */
@FunctionalInterface
public interface ConnectionSource {
    Connection open() throws SQLException;
}
