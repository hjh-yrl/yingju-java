package com.yingju.mapper;

import com.yingju.entity.ProjectSkill;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * [v271] 项目-skill 绑定。复合主键，不用 BaseMapper（MP 不支持复合主键回写）。
 */
public interface ProjectSkillMapper {

    @Select("SELECT skill_id FROM project_skills WHERE project_id = #{projectId}")
    List<String> selectSkillIds(@Param("projectId") String projectId);

    @Insert("INSERT IGNORE INTO project_skills (project_id, skill_id, created_at) "
            + "VALUES (#{projectId}, #{skillId}, NOW(3))")
    int insertIgnore(@Param("projectId") String projectId, @Param("skillId") String skillId);

    @Delete("DELETE FROM project_skills WHERE project_id = #{projectId}")
    int deleteByProject(@Param("projectId") String projectId);

    @Delete("DELETE FROM project_skills WHERE skill_id = #{skillId}")
    int deleteBySkill(@Param("skillId") String skillId);
}
