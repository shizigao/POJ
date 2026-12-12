package com.persimmon.pojbackend.vo;

import com.baomidou.mybatisplus.core.metadata.IPage;
import java.util.List;
import java.util.function.Function;

public record PageVO<T>(long page, long size, long total, List<T> records) {
    public static <S, T> PageVO<T> from(IPage<S> result, Function<S, T> mapper) {
        List<T> records = result.getRecords().stream().map(mapper).toList();
        return new PageVO<>(result.getCurrent(), result.getSize(), result.getTotal(), records);
    }
}
