package com.exchange.dmr.cn.agent.integration;
/** Standalone Java 21 regression runner (no commercial model, no remote database). */
public final class AllChecks {
 public static void main(String[] args)throws Exception{
  com.exchange.dmr.cn.agent.extension.V36Checks.main(new String[0]);
  com.exchange.dmr.cn.agent.persistence.schema.ConversationV36Checks.main(new String[0]);
  com.exchange.dmr.cn.agent.runtime.AgentRuntimeChecks.main(new String[0]);
  ExtendedChecks.main(new String[0]);
  com.exchange.dmr.cn.agent.persistence.schema.ManagedSchemaChecks.main(new String[0]);
  com.exchange.dmr.cn.agent.runtime.lifecycle.TaskLifecycleChecks.main(new String[0]);
  AgentV5Checks.main(new String[0]);
  AgentV6Checks.main(new String[0]);
  AgentV7Checks.main(new String[0]);
  AgentV8Checks.main(new String[0]);
  com.exchange.dmr.cn.agent.runtime.chat.ChatV9Checks.main(new String[0]);com.exchange.dmr.cn.agent.runtime.chat.ChatV10Checks.main(new String[0]);com.exchange.dmr.cn.agent.control.ControlV11Checks.main(new String[0]);com.exchange.dmr.cn.agent.role.RoleV12Checks.main(new String[0]);com.exchange.dmr.cn.agent.middleware.MiddlewareV13Checks.main(new String[0]);com.exchange.dmr.cn.agent.runtime.chat.DatabaseAdmissionChecks.main(new String[0]);com.exchange.dmr.cn.agent.middleware.RuntimeV14Checks.main(new String[0]);com.exchange.dmr.cn.agent.role.PresentationV16Checks.main(new String[0]);UnifiedProtocolV18Checks.main(new String[0]);DataGuardV19Checks.main(new String[0]);RuntimeV20Checks.main(new String[0]);RuntimeV21Checks.main(new String[0]);RuntimeV22Checks.main(new String[0]);RuntimeV23Checks.main(new String[0]);RuntimeV24Checks.main(new String[0]);RuntimeV25Checks.main(new String[0]);RuntimeV26Checks.main(new String[0]);RuntimeV27Checks.main(new String[0]);com.exchange.dmr.cn.agent.persistence.schema.RuntimeV28Checks.main(new String[0]);RuntimeV29Checks.main(new String[0]);com.exchange.dmr.cn.agent.persistence.schema.RuntimeV30Checks.main(new String[0]);RuntimeV31Checks.main(new String[0]);RuntimeV32Checks.main(new String[0]);RuntimeV33Checks.main(new String[0]);RuntimeV34Checks.main(new String[0]);RuntimeV35Checks.main(new String[0]);System.out.println("ALL LOCAL CHECKS PASSED");
 }
}
