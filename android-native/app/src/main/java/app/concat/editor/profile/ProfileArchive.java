// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.profile;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/** Transport for the explicitly versioned current-format snapshot only. */
public final class ProfileArchive {
    public static final long MAX_BYTES=8L*1024*1024*1024;
    public static final int MAX_ENTRIES=100000;
    public static final String RECEIPT=".bkcut-android-transfer-v1.json";
    private ProfileArchive() {}
    public static final class Entry {
        public final String path,sha256;public final long bytes;
        public Entry(String path,long bytes,String sha256) throws IOException {
            safeName(path);if(bytes<0||bytes>MAX_BYTES||!sha256.matches("[a-f0-9]{64}"))throw failure();
            this.path=path;this.bytes=bytes;this.sha256=sha256;
        }
    }

    public static void safeDirectory(Path path) throws IOException {
        if(!path.isAbsolute()||!path.normalize().equals(path))throw failure();
        for(Path p=path;p!=null;p=p.getParent()) {
            BasicFileAttributes a=Files.readAttributes(p,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
            if(!a.isDirectory()||a.isSymbolicLink())throw failure();
        }
    }
    public static Path childDirectory(Path parent,String name) throws IOException {
        safeName(name);if(name.indexOf('/')>=0)throw failure();safeDirectory(parent);
        Path path=parent.resolve(name);
        if(!Files.exists(path,LinkOption.NOFOLLOW_LINKS))Files.createDirectory(path);
        safeDirectory(path);return path;
    }
    public static byte[] boundedRead(Path path,int maximum) throws IOException {
        BasicFileAttributes a=regular(path);
        if(a.size()>maximum)throw failure();
        try(InputStream in=Files.newInputStream(path,StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)) {
            java.io.ByteArrayOutputStream out=new java.io.ByteArrayOutputStream();byte[] buf=new byte[32768];int n;
            while((n=in.read(buf))!=-1){if(out.size()+n>maximum)throw failure();out.write(buf,0,n);}return out.toByteArray();
        }
    }
    public static String sha256(Path path) throws IOException {
        regular(path);try(InputStream in=Files.newInputStream(path,StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)) {
            return copy(in,null,MAX_BYTES,new AtomicBoolean()).sha256;
        }
    }
    public static final class Digest {
        public final long bytes;public final String sha256;
        Digest(long bytes,String sha256){this.bytes=bytes;this.sha256=sha256;}
    }
    public static Digest copy(InputStream in,OutputStream out,long limit,AtomicBoolean cancelled) throws IOException {
        MessageDigest digest=digest();byte[] buf=new byte[65536];long total=0;int n;
        while((n=in.read(buf))!=-1) {
            if(cancelled.get())throw new IOException("Transfer cancelled");
            if(n>limit-total)throw new IOException("Transfer exceeds current format size limit");
            total+=n;digest.update(buf,0,n);if(out!=null)out.write(buf,0,n);
        }
        return new Digest(total,hex(digest.digest()));
    }
    public static void create(Path root,Path archive,List<Entry> files,List<String> directories,
                              AtomicBoolean cancelled) throws IOException {
        safeDirectory(root);safeDirectory(archive.getParent());
        if(files.size()+directories.size()>MAX_ENTRIES)throw failure();
        Set<String> names=new HashSet<>();long total=0;
        try(FileChannel channel=FileChannel.open(archive,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)) {
            ZipOutputStream zip=new ZipOutputStream(Channels.newOutputStream(channel));
            for(String directory:directories) {
                safeName(directory);if(!names.add(directory))throw failure();safeDirectory(root.resolve(directory));
                zip.putNextEntry(new ZipEntry(directory+"/"));zip.closeEntry();
            }
            for(Entry file:files) {
                if(cancelled.get())throw new IOException("Transfer cancelled");
                if(!names.add(file.path)||file.bytes>MAX_BYTES-total)throw failure();
                Path path=root.resolve(file.path);BasicFileAttributes before=regular(path);
                if(before.size()!=file.bytes)throw failure();
                zip.putNextEntry(new ZipEntry(file.path));Digest actual;
                try(InputStream in=Files.newInputStream(path,StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)) {
                    actual=copy(in,zip,file.bytes,cancelled);
                }
                zip.closeEntry();BasicFileAttributes after=regular(path);
                if(actual.bytes!=file.bytes||!actual.sha256.equals(file.sha256)
                    ||before.size()!=after.size()||!before.lastModifiedTime().equals(after.lastModifiedTime())
                    ||(before.fileKey()!=null&&!before.fileKey().equals(after.fileKey())))throw failure();
                total+=actual.bytes;
            }
            if(!names.contains(RECEIPT))throw failure();
            zip.finish();zip.flush();channel.force(true);zip.close();
            // The ZIP stream closes only after all completed bytes have been synced.
        }
    }

    /** The caller allocates a new attempt name before this call. Partial attempts remain private. */
    public static void extract(InputStream source,Path destination,AtomicBoolean cancelled) throws IOException {
        safeDirectory(destination.getParent());Files.createDirectory(destination);safeDirectory(destination);
        Set<String> names=new HashSet<>(),members=new HashSet<>();long total=0;int count=0;boolean receipt=false;
        try(ZipInputStream zip=new ZipInputStream(source)) {
            ZipEntry entry;
            while((entry=zip.getNextEntry())!=null) {
                if(cancelled.get())throw new IOException("Transfer cancelled");
                String name=entry.getName();if(entry.isDirectory())name=name.substring(0,name.length()-1);
                safeName(name);
                if(!names.add(name)||++count>MAX_ENTRIES||entry.getSize()>MAX_BYTES-total)throw failure();
                Path file=destination.resolve(name);Path parent=destination;
                String[] pieces=name.split("/");
                String prefix="";
                for(int i=0;i<pieces.length-1;i++) {
                    prefix=prefix.isEmpty()?pieces[i]:prefix+"/"+pieces[i];
                    members.add(prefix);if(members.size()>MAX_ENTRIES)throw failure();
                    parent=childDirectory(parent,pieces[i]);
                }
                members.add(name);if(members.size()>MAX_ENTRIES)throw failure();
                if(entry.isDirectory()) {
                    childDirectory(parent,pieces[pieces.length-1]);
                    // closeEntry would otherwise drain arbitrary uncounted directory data.
                    if(zip.read()!=-1)throw failure();
                }
                else {
                    if(name.equals(RECEIPT)&&entry.getSize()>8*1024*1024)throw failure();
                    try(FileChannel out=FileChannel.open(file,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)) {
                        long limit=Math.min(MAX_BYTES-total,name.equals(RECEIPT)?8L*1024*1024:MAX_BYTES);
                        Digest copied=copy(zip,Channels.newOutputStream(out),limit,cancelled);total+=copied.bytes;out.force(true);
                    }
                    if(name.equals(RECEIPT))receipt=true;
                }
                zip.closeEntry();
            }
        }
        if(!receipt)throw new IOException("Current profile snapshot receipt is missing");
    }
    private static void safeName(String name) throws IOException {
        if(name==null||name.isEmpty()||name.length()>32768||name.startsWith("/")||name.contains("\\")
            ||name.split("/",-1).length>64)throw failure();
        for(String part:name.split("/",-1)) {
            if(part.isEmpty()||part.equals(".")||part.equals("..")||part.indexOf(':')>=0)throw failure();
            for(int i=0;i<part.length();i++)if(Character.isISOControl(part.charAt(i)))throw failure();
        }
    }
    private static BasicFileAttributes regular(Path path) throws IOException {
        safeDirectory(path.getParent());
        BasicFileAttributes a=Files.readAttributes(path,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
        if(!a.isRegularFile()||a.isSymbolicLink())throw failure();
        try { if(((Number)Files.getAttribute(path,"unix:nlink",LinkOption.NOFOLLOW_LINKS)).longValue()!=1)throw failure(); }
        catch(UnsupportedOperationException ignored) { /* Java transport is private; native validation remains mandatory. */ }
        return a;
    }
    private static MessageDigest digest(){try{return MessageDigest.getInstance("SHA-256");}catch(NoSuchAlgorithmException e){throw new AssertionError(e);}}
    private static String hex(byte[] bytes){StringBuilder out=new StringBuilder();for(byte b:bytes)out.append(String.format(java.util.Locale.ROOT,"%02x",b&255));return out.toString();}
    private static IOException failure(){return new IOException("Unsafe or inconsistent profile archive");}
}
