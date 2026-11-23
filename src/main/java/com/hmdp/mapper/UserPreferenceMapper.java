package com.hmdp.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hmdp.entity.UserPreference;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

public interface UserPreferenceMapper extends BaseMapper<UserPreference> {

    @Select("SELECT * FROM tb_user_preference WHERE user_id = #{userId} "
            + "ORDER BY weight DESC, updated_at DESC LIMIT #{limit}")
    List<UserPreference> findTop(@Param("userId") Long userId, @Param("limit") int limit);
}
