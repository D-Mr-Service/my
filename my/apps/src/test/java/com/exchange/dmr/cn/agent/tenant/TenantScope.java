package com.exchange.dmr.cn.agent.tenant;
import java.nio.file.*;import java.io.*;
/** Local operator chooses tenant. Not a remote authentication mechanism. */
public record TenantScope(String id,Path root){
 public static TenantScope open(Path home,String id)throws IOException{if(!id.matches("[a-zA-Z0-9_-]{1,64}"))throw new IllegalArgumentException("Invalid tenant");Path dir=home.toAbsolutePath().normalize();Files.createDirectories(dir);if(Files.isSymbolicLink(dir))throw new IOException("Unsafe home");dir=child(dir,"tenants");dir=child(dir,id);return new TenantScope(id,dir);}
 public static Path child(Path parent,String name)throws IOException{if(!name.matches("[a-zA-Z0-9_.-]{1,80}")||name.equals(".")||name.equals(".."))throw new IllegalArgumentException("Invalid path");Path p=parent.resolve(name);if(Files.isSymbolicLink(p))throw new IOException("Symlink denied");Files.createDirectories(p);return p;}
 public Path dir(String name)throws IOException{return child(root,name);}
}
