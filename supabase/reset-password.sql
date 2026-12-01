-- ============================================================
--  Control Parental - recuperar el acceso del padre
--  Supabase > SQL Editor > New query > pega esto > Run
-- ============================================================


-- PASO 1. Mira los correos que existen.
--         Copia el tuyo (el que tiene last_sign_in_at con fecha).
select email, created_at, last_sign_in_at
from auth.users
order by created_at;


-- PASO 2. Pon una clave nueva.
--         Cambia SOLO las dos lineas marcadas y pulsa Run.
do $$
declare
  v_email text := 'davis.fernandez@oteima.ac.pa';   -- <-- tu correo
  v_pass  text := 'CAMBIAME-123';                   -- <-- tu clave nueva (6+ caracteres)
begin
  update auth.users
     set encrypted_password = crypt(v_pass, gen_salt('bf')),
         updated_at = now(),
         email_confirmed_at = coalesce(email_confirmed_at, now())
   where email = v_email;

  if not found then
    raise exception 'No existe ninguna cuenta con ese correo. Revisa el PASO 1.';
  end if;

  raise notice 'Listo. Ya puedes entrar al panel con % y la clave nueva.', v_email;
end $$;


-- PASO 3. Comprueba que quedo guardado (debe salir tu correo y la fecha de ahora).
select email, updated_at
from auth.users
where email = 'davis.fernandez@oteima.ac.pa';
