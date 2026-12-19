package com.exchange.dmr.cn.auth;

import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicLong;
import static com.exchange.dmr.cn.auth.AuthService.Action.*;

/** Real ML-DSA/JWT, deterministic clock and transactional in-memory fixture. No production state. */
public final class AuthLeaseChecks {
    private static final String IP="127.0.0.1";
    private static int checks;
    private static void check(boolean condition,String name){if(!condition)throw new AssertionError(name);checks++;System.out.println("PASS "+name);}
    public static void main(String[] args)throws Exception{run();}
    public static void run()throws Exception{
        checks=0;
        Properties p=new Properties(); AuthState.initialize(p,false);
        p.setProperty("max_online","1");
        AtomicLong now=new AtomicLong(1000000);
        AuthService s=new AuthService(new AuthService.Store(){public <T>T transaction(AuthService.Work<T> work)throws Exception{return work.apply(p);}},now::get);
        var initial=s.handle(new AuthService.Request(REGISTER,IP,Map.of(),null,null,null,null));
        byte[] file=Crypto.un64((String)initial.body().get("key_file"));
        String publicKey=p.getProperty("public_key"),seed=p.getProperty("jwt_seed");
        check(initial.status()==200&&publicKey!=null,"one-time real key issuance");
        var first=login(s,file); check(first.status()==200,"valid owner login");
        var conflict=login(s,file);check(conflict.status()==409&&"SESSION_LIMIT".equals(conflict.body().get("error")),"active login limit retained");
        check(call(s,HEARTBEAT,"bad",null).status()==401,"invalid token cannot renew lease");
        now.addAndGet(60);check(call(s,HEARTBEAT,first.tokens().access(),null).status()==200,"valid heartbeat renews independent lease");
        now.addAndGet(29);check(call(s,REQUIRE_SESSION,first.tokens().access(),null).status()==200,"live JWT still authorized");
        now.addAndGet(59);check(call(s,REQUIRE_SESSION,first.tokens().access(),null).status()==200,"heartbeat extends beyond initial lease");
        now.addAndGet(2);check(call(s,REQUIRE_SESSION,first.tokens().access(),null).status()==401,"expired lease denies ordinary API despite valid JWT");
        check(call(s,REFRESH,null,first.tokens().refresh()).status()==401,"expired refresh cannot resurrect lease");
        check(call(s,HEARTBEAT,first.tokens().access(),null).status()==401,"late heartbeat cannot resurrect lease");
        var second=login(s,file);check(second.status()==200,"expired slot released for verified login");
        check(call(s,LOGOUT,second.tokens().access(),null).status()==200,"explicit logout revokes server session");
        check(call(s,HEARTBEAT,second.tokens().access(),null).status()==401,"in-flight late heartbeat cannot revive revoked session");
        check(call(s,REFRESH,null,second.tokens().refresh()).status()==401,"revoked refresh rejected");
        var third=login(s,file);check(third.status()==200,"logout releases slot immediately");
        var rotated=call(s,REFRESH,null,third.tokens().refresh());check(rotated.status()==200,"refresh rotation preserved");
        check(call(s,REFRESH,null,third.tokens().refresh()).status()==401,"old refresh token remains invalid");
        check(AuthService.invalidateOnStartup(p),"backend startup invalidates persisted sessions");
        check(call(s,REQUIRE_SESSION,rotated.tokens().access(),null).status()==401,"pre-restart JWT rejected");
        check(publicKey.equals(p.getProperty("public_key"))&&seed.equals(p.getProperty("jwt_seed"))&&"1".equals(p.getProperty("max_online")),"owner key, signing seed and settings preserved");
        check(login(s,file).status()==200,"same owner key logs in after restart");
        check(s.handle(new AuthService.Request(REGISTER,IP,Map.of(),null,null,null,null)).status()==409,"registration cannot reopen");
        java.util.Arrays.fill(file,(byte)0);
        System.out.println("AUTH LEASE PASS "+checks);
    }
    private static AuthService.Result login(AuthService s,byte[] file)throws Exception{return s.handle(new AuthService.Request(LOGIN,IP,Map.of(),file,null,null,null));}
    private static AuthService.Result call(AuthService s,AuthService.Action a,String access,String refresh)throws Exception{return s.handle(new AuthService.Request(a,IP,Map.of(),null,null,access,refresh));}
}
