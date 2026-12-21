package io.github.kiravideo.account;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

@TableName("users")
final class AccountRow {

    @TableId(type = IdType.AUTO)
    Long id;

    String username;
    String passwordHash;
}
