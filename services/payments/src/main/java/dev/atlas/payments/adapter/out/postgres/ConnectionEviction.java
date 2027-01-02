package dev.atlas.payments.adapter.out.postgres;

import com.zaxxer.hikari.SQLExceptionOverride;
import java.sql.SQLException;

/**
 * Says which errors drop a connection from its pool, beyond those the pool knows. A session that reports a read-only
 * transaction is on a server that has stopped being the primary, so it is no use again (architecture, section 7.5).
 */
public final class ConnectionEviction implements SQLExceptionOverride {

    @java.lang.Override
    public Override adjudicate(SQLException failure) {
        return "25006".equals(failure.getSQLState()) ? Override.MUST_EVICT : Override.CONTINUE_EVICT;
    }
}
