package com.exchange.dmr.cn.agent.tenant;
import java.sql.*;
/** DB identity is bound to tenant; never derive tenant authority from model text. */
public final class PostgresTenant {
 private PostgresTenant(){}
 public static Connection open(String url,String user,String password,String tenant)throws SQLException{if(!url.startsWith("jdbc:postgresql:")||!tenant.matches("[a-zA-Z0-9_-]{1,45}"))throw new IllegalArgumentException("PostgreSQL tenant config");Connection c=DriverManager.getConnection(url,user,password);try(var s=c.prepareStatement("SELECT current_user,rolsuper,rolbypassrls FROM pg_roles WHERE rolname=current_user");var r=s.executeQuery()){if(!r.next()||!r.getString(1).equals("agent_tenant_"+tenant)||r.getBoolean(2)||r.getBoolean(3))throw new SQLException("DB user must be the restricted tenant role agent_tenant_<id>");return c;}catch(Exception e){c.close();throw e;}}
}
