-- ============================================================
--  Control Parental - ver cuentas y poner una clave nueva
--  Supabase > SQL Editor > New query > pega > Run
-- ============================================================

-- 1) Ver todas las cuentas creadas (para confirmar el correo)
select email, created_at, last_sign_in_at
from auth.users
order by created_at;


-- 2) Poner una clave nueva a tu cuenta.
--    CAMBIA el correo y la clave antes de ejecutar esta parte.
--    La clave debe tener 6 caracteres o mas.

update auth.users
set encrypted_password = extensions.crypt('CAMBIA-ESTA-CLAVE-123', extensions.gen_salt('bf')),
    updated_at = now(),
    email_confirmed_at = coalesce(email_confirmed_at, now())
where email = 'davis.fernandez@oteima.ac.pa';


-- 3) Verificar: debe devolver 1 fila con tu correo
select email, updated_at
from auth.users
where email = 'davis.fernandez@oteima.ac.pa';
