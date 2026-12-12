package com.persimmon.pojbackend.vo;

import com.persimmon.pojbackend.entity.User;
import lombok.*;

@Data
@AllArgsConstructor
@NoArgsConstructor
public class UserVO {

    String id;
    String username;
    String nickname;
    String role;

    public static UserVO toUserVO(User user){
        UserVO userVO = new UserVO();
        userVO.setId(String.valueOf(user.getId()));
        userVO.setUsername(user.getUsername());
        userVO.setNickname(user.getNickname());
        userVO.setRole(user.getRole());
        return userVO;
    }
}