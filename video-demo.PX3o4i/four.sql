SELECT r.a FROM R r, S s, R t, S u WHERE r.b = s.b AND r.a = t.a AND t.b = u.b;
