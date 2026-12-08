/*
 * Copyright (c) 2008, 2013, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.  Oracle designates this
 * particular file as subject to the "Classpath" exception as provided
 * by Oracle in the LICENSE file that accompanied this code.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 */

package com.termux.shared.file.filesystem;

import com.termux.shared.CommonValues;

import android.os.Build;
import android.system.StructStat;

import androidx.annotation.NonNull;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.TimeUnit;
import java.util.Set;
import java.util.HashSet;

/**
 * Unix implementation of PosixFileAttributes.
 * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r3:libcore/ojluni/src/main/java/sun/nio/fs/UnixFileAttributes.java
 */

public class FileAttributes {
    private String filePath;

    private int stMode;
    private long stIno;
    private long stDev;
    private long stRdev;
    private long stNlink;
    private int stUid;
    private int stGid;
    private long stSize;
    private long stBlksize;
    private long stBlocks;
    private long stAtimeSec;
    private long stAtimeNsec;
    private long stMtimeSec;
    private long stMtimeNsec;
    private long stCtimeSec;
    private long stCtimeNsec;

    // created lazily
    private volatile String owner;
    private volatile String group;

    private FileAttributes(String filePath) {
        this.filePath = filePath;
    }

    public static FileAttributes get(String filePath, boolean followLinks) throws IOException {
        FileAttributes fileAttributes;

        if (filePath == null || filePath.isEmpty())
        {
            fileAttributes = new FileAttributes((String) null);
        }
        else
        {
            fileAttributes = new FileAttributes(new File(filePath).getAbsolutePath());
        }

        if (followLinks) {
            NativeDispatcher.stat(filePath, fileAttributes);
        } else {
            NativeDispatcher.lstat(filePath, fileAttributes);
        }

        return fileAttributes;
    }

    public String file() {
        if (filePath != null)
        {
            return filePath;
        }
        else
        {
            return null;
        }
    }

    public long blksize() {
        return stBlksize;
    }

    public long blocks() {
        return stBlocks;
    }

    public long rdev() {
        return stRdev;
    }

    public long nlink() {
        return stNlink;
    }

    private static FileTime toFileTime(long sec, long nsec) {
        if (nsec == 0) {
            return FileTime.from(sec, TimeUnit.SECONDS);
        } else {
            // truncate to microseconds to avoid overflow with timestamps
            // way out into the future. We can re-visit this if FileTime
            // is updated to define a from(secs,nsecs) method.
            long micro = sec * 1000000L + nsec / 1000L;
            return FileTime.from(micro, TimeUnit.MICROSECONDS);
        }
    }

    public FileTime lastAccessTime() {
        return toFileTime(stAtimeSec, stAtimeNsec);
    }

    public FileTime lastModifiedTime() {
        return toFileTime(stMtimeSec, stMtimeNsec);
    }

    public FileTime lastChangeTime() {
        return toFileTime(stCtimeSec, stCtimeNsec);
    }

    private static String getEntryString(String label, Object value) {
        return label + ": `" + value + "`";
    }

    private boolean isFileType(int type) {
        return (stMode & UnixConstants.S_IFMT) == type;
    }

    public boolean isRegularFile() {
        return isFileType(UnixConstants.S_IFREG);
    }

    public boolean isDirectory() {
        return isFileType(UnixConstants.S_IFDIR);
    }

    public boolean isSymbolicLink() {
        return isFileType(UnixConstants.S_IFLNK);
    }

    public boolean isCharacter() {
        return isFileType(UnixConstants.S_IFCHR);
    }

    public boolean isFifo() {
        return isFileType(UnixConstants.S_IFIFO);
    }

    public boolean isSocket() {
        return isFileType(UnixConstants.S_IFSOCK);
    }

    public boolean isBlock() {
        return isFileType(UnixConstants.S_IFBLK);
    }

    public long size() {
        return stSize;
    }

    public String owner() {
        if (owner == null) {
            synchronized (this) {
                if (owner == null) {
                    owner = Integer.toString(stUid);
                }
            }
        }
        return owner;
    }

    public String group() {
        if (group == null) {
            synchronized (this) {
                if (group == null) {
                    group = Integer.toString(stGid);
                }
            }
        }
        return group;
    }

    public Set<FilePermission> permissions() {
        int bits = stMode & UnixConstants.S_IAMB;
        HashSet<FilePermission> perms = new HashSet<>();

        if ((bits & UnixConstants.S_IRUSR) > 0)
        {
            perms.add(FilePermission.OWNER_READ);
        }
        if ((bits & UnixConstants.S_IWUSR) > 0)
        {
            perms.add(FilePermission.OWNER_WRITE);
        }
        if ((bits & UnixConstants.S_IXUSR) > 0)
        {
            perms.add(FilePermission.OWNER_EXECUTE);
        }

        if ((bits & UnixConstants.S_IRGRP) > 0)
        {
            perms.add(FilePermission.GROUP_READ);
        }
        if ((bits & UnixConstants.S_IWGRP) > 0)
        {
            perms.add(FilePermission.GROUP_WRITE);
        }
        if ((bits & UnixConstants.S_IXGRP) > 0)
        {
            perms.add(FilePermission.GROUP_EXECUTE);
        }

        if ((bits & UnixConstants.S_IROTH) > 0)
        {
            perms.add(FilePermission.OTHERS_READ);
        }
        if ((bits & UnixConstants.S_IWOTH) > 0)
        {
            perms.add(FilePermission.OTHERS_WRITE);
        }
        if ((bits & UnixConstants.S_IXOTH) > 0)
        {
            perms.add(FilePermission.OTHERS_EXECUTE);
        }

        return perms;
    }

    public void loadFromStructStat(StructStat structStat) {
        this.stMode = structStat.st_mode;
        this.stIno = structStat.st_ino;
        this.stDev = structStat.st_dev;
        this.stRdev = structStat.st_rdev;
        this.stNlink = structStat.st_nlink;
        this.stUid = structStat.st_uid;
        this.stGid = structStat.st_gid;
        this.stSize = structStat.st_size;
        this.stBlksize = structStat.st_blksize;
        this.stBlocks = structStat.st_blocks;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            this.stAtimeSec = structStat.st_atim.tv_sec;
            this.stAtimeNsec = structStat.st_atim.tv_nsec;
            this.stMtimeSec = structStat.st_mtim.tv_sec;
            this.stMtimeNsec = structStat.st_mtim.tv_nsec;
            this.stCtimeSec = structStat.st_ctim.tv_sec;
            this.stCtimeNsec = structStat.st_ctim.tv_nsec;
        } else {
            this.stAtimeSec = structStat.st_atime;
            this.stAtimeNsec = 0;
            this.stMtimeSec = structStat.st_mtime;
            this.stMtimeNsec = 0;
            this.stCtimeSec = structStat.st_ctime;
            this.stCtimeNsec = 0;
        }
    }

    public String getFileString() {
        return getEntryString("File", file());
    }

    public String getTypeString() {
        return getEntryString("Type", FileTypes.getFileType(this).getName());
    }

    public String getSizeString() {
        return getEntryString("Size", size());
    }

    public String getBlocksString() {
        return getEntryString("Blocks", blocks());
    }

    public String getIOBlockString() {
        return getEntryString("IO Block", blksize());
    }

    public String getDeviceString() {
        return getEntryString("Device", Long.toHexString(stDev));
    }

    public String getInodeString() {
        return getEntryString("Inode", stIno);
    }

    public String getLinksString() {
        return getEntryString("Links", nlink());
    }

    public String getDeviceTypeString() {
        return getEntryString("Device Type", rdev());
    }

    public String getOwnerString() {
        return getEntryString("Owner", owner());
    }

    public String getGroupString() {
        return getEntryString("Group", group());
    }

    public String getPermissionString() {
        return getEntryString("Permissions", FilePermissions.toString(permissions()));
    }

    public String getAccessTimeString() {
        return getEntryString("Access Time", lastAccessTime());
    }

    public String getModifiedTimeString() {
        return getEntryString("Modified Time", lastModifiedTime());
    }

    public String getChangeTimeString() {
        return getEntryString("Change Time", lastChangeTime());
    }

    @NonNull
    @Override
    public String toString() {
        return getFileAttributesLogString(this);
    }

    public static String getFileAttributesLogString(final FileAttributes fileAttributes) {
        if (fileAttributes == null) {
            return CommonValues.NULL_STRING;
        }

        StringBuilder logString = new StringBuilder();

        logString.append(fileAttributes.getFileString());

        logString.append("\n").append(fileAttributes.getTypeString());

        logString.append("\n").append(fileAttributes.getSizeString());
        logString.append("\n").append(fileAttributes.getBlocksString());
        logString.append("\n").append(fileAttributes.getIOBlockString());

        logString.append("\n").append(fileAttributes.getDeviceString());
        logString.append("\n").append(fileAttributes.getInodeString());
        logString.append("\n").append(fileAttributes.getLinksString());

        if (fileAttributes.isBlock() || fileAttributes.isCharacter())
        {
            logString.append("\n").append(fileAttributes.getDeviceTypeString());
        }

        logString.append("\n").append(fileAttributes.getOwnerString());
        logString.append("\n").append(fileAttributes.getGroupString());
        logString.append("\n").append(fileAttributes.getPermissionString());

        logString.append("\n").append(fileAttributes.getAccessTimeString());
        logString.append("\n").append(fileAttributes.getModifiedTimeString());
        logString.append("\n").append(fileAttributes.getChangeTimeString());

        return logString.toString();
    }

}
