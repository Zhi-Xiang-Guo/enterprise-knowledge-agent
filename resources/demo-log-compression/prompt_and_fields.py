#!/usr/bin/env python3
"""只测字符数；无 LLM 调用，不把字符节省比例冒充 token 节省比例。"""
import json


def dump(value):
    return json.dumps(value, ensure_ascii=False, separators=(',', ':'))


def report(name, raw, compact):
    print(f'{name}: {len(raw)} -> {len(compact)} chars; '
          f'saved={100 * (1 - len(compact) / len(raw)):.2f}%')


if __name__ == '__main__':
    report('Prompt', '请你仔细认真地帮我详细分析以下内容', '分析：')
    points = [{'point_x_coordinate': 1, 'point_y_coordinate': 2} for _ in range(1000)]
    table = {'columns': ['point_x_coordinate', 'point_y_coordinate'], 'rows': [[1, 2] for _ in points]}
    assert [dict(zip(table['columns'], row)) for row in table['rows']] == points
    report('1000 points (including column dictionary)', dump(points), dump(table))
    print('字符数不等于 token 数；token 节省须使用目标模型 tokenizer 或请求 usage 实测。')
