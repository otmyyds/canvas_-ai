-- 画布内容 revision 与自由元素规范化表
alter table boards add column revision integer not null default 0;

create table if not exists board_canvas_elements
(
    id           char(36)     primary key,
    board_id     char(36)     not null references boards (id) on delete cascade,
    element_id   varchar(255) not null,
    element_type varchar(64)  not null,
    record_json  text         not null,
    x            real,
    y            real,
    width        real,
    height       real,
    asset_id     char(36),
    version      integer      not null default 1,
    created_at   timestamp    not null,
    updated_at   timestamp    not null,
    unique (board_id, element_id)
);

create index if not exists idx_canvas_elements_board on board_canvas_elements (board_id, x, y);

create table if not exists board_canvas_bindings
(
    id           char(36)     primary key,
    board_id     char(36)     not null references boards (id) on delete cascade,
    binding_id   varchar(255) not null,
    binding_type varchar(64)  not null,
    record_json  text         not null,
    version      integer      not null default 1,
    created_at   timestamp    not null,
    updated_at   timestamp    not null,
    unique (board_id, binding_id)
);

create index if not exists idx_canvas_bindings_board on board_canvas_bindings (board_id);
