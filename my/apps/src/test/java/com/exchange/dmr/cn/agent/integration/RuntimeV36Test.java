package com.exchange.dmr.cn.agent.integration;

import com.exchange.dmr.cn.agent.extension.V36Checks;
import com.exchange.dmr.cn.agent.persistence.schema.ConversationV36Checks;
import org.junit.jupiter.api.Test;

public final class RuntimeV36Test {
 @Test void extensionAndExecution() throws Exception { V36Checks.main(new String[0]); }
 @Test void conversation() throws Exception { ConversationV36Checks.main(new String[0]); }
}
