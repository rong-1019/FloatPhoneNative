package app.floatphone.native.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/** 设置表：settings(key, value)，值统一用字符串存，复杂结构自行序列化。 */
@Entity(tableName = "settings")
data class Setting(
    @PrimaryKey
    @ColumnInfo(name = "key")
    val key: String,

    @ColumnInfo(name = "value")
    val value: String
)
