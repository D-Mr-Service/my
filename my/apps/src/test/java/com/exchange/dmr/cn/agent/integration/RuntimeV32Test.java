package com.exchange.dmr.cn.agent.integration;
import org.junit.jupiter.api.Test;
public final class RuntimeV32Test {
 @Test void localChecks() throws Exception { RuntimeV32Checks.main(new String[0]); }
 @Test void actualSocketTimeout() throws Exception { RuntimeV32Checks.main(new String[]{"--real-timeout"}); }
}
