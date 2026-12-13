package dev.aiharness.toolchain.support;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/** Build archive using stored, four-byte aligned entries; no shell commands or desktop SDK tools. */
public final class ArchiveMain {
 public static void main(String[] args) throws Exception {
  if(args.length!=3)throw new IllegalArgumentException("resource.apk dexDirectory output.apk");
  File output=new File(args[2]);Set<String> names=new HashSet<>();
  try(Counting out=new Counting(new FileOutputStream(output));ZipOutputStream zip=new ZipOutputStream(out);ZipFile resources=new ZipFile(args[0])){
   for(Enumeration<? extends ZipEntry> e=resources.entries();e.hasMoreElements();){ZipEntry entry=e.nextElement();if(entry.isDirectory()||entry.getName().startsWith("META-INF/"))continue;try(InputStream in=resources.getInputStream(entry)){add(zip,out,names,entry.getName(),in.readAllBytes());}}
   File[] dex=new File(args[1]).listFiles((d,n)->n.matches("classes[0-9]*\\.dex"));if(dex==null||dex.length==0)throw new IOException("No dex output");Arrays.sort(dex);
   for(File file:dex)add(zip,out,names,file.getName(),Files.readAllBytes(file.toPath()));
  }
 }
 private static void add(ZipOutputStream zip,Counting out,Set<String> names,String name,byte[] bytes)throws Exception{
  if(!names.add(name))throw new IOException("Duplicate entry "+name);ZipEntry entry=new ZipEntry(name);entry.setMethod(ZipEntry.STORED);entry.setTime(0);CRC32 crc=new CRC32();crc.update(bytes);entry.setCrc(crc.getValue());entry.setSize(bytes.length);entry.setCompressedSize(bytes.length);
  // setTime(0) adds an extended timestamp; use a DOS-representable fixed date instead.
  entry.setTime(315532800000L);int padding=(int)((4-(out.count+30+name.getBytes("UTF-8").length+4)%4)%4);byte[] extra=new byte[4+padding];extra[0]=(byte)0xfe;extra[1]=(byte)0xca;extra[2]=(byte)padding;entry.setExtra(extra);
  zip.putNextEntry(entry);zip.write(bytes);zip.closeEntry();
 }
 private static final class Counting extends FilterOutputStream {long count;Counting(OutputStream out){super(out);}public void write(int b)throws IOException{out.write(b);count++;}public void write(byte[]b,int o,int l)throws IOException{out.write(b,o,l);count+=l;}}
}
